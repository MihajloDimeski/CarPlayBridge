package com.example.carplaybridge

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

enum class VideoFramingMode {
    ANNEX_B_RAW,
    AIRPLAY_128B_AVCC
}

class VideoStreamEncoder(
    private val context: Context
) : Closeable {

    companion object {
        private const val LOG_TAG = "Video"

        const val VIDEO_WIDTH = 1152
        const val VIDEO_HEIGHT = 432
        const val VIDEO_DPI = 160
        const val VIDEO_FPS = 30
        const val VIDEO_BITRATE = 2_000_000
        const val I_FRAME_INTERVAL_SEC = 1
        const val PREFERRED_ENCODER_NAME = "c2.android.avc.encoder"
    }

    private var mediaCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var dashboardPresentation: CarDashboardPresentation? = null

    @Volatile
    private var running: Boolean = false

    private var cachedSpsPps: ByteArray? = null

    /**
     * Initializes the 1152x432 H.264 Baseline encoder (preferring c2.android.avc.encoder),
     * attaches a VirtualDisplay (from MediaProjection or built-in CarDashboardPresentation),
     * and streams SPS/PPS and Annex-B H.264 NAL units to [outputStream] until stopped or cancelled.
     */
    suspend fun startAndStream(
        outputStream: OutputStream,
        mediaProjection: MediaProjection?,
        useCarDashboardPresentation: Boolean,
        framingMode: VideoFramingMode = VideoFramingMode.ANNEX_B_RAW
    ) = withContext(Dispatchers.IO) {
        stopInternal()

        val codec = createAvcEncoder()
        mediaCodec = codec

        val format = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC,
            VIDEO_WIDTH,
            VIDEO_HEIGHT
        ).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SEC)
            setInteger(
                MediaFormat.KEY_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
            )
            setInteger(
                MediaFormat.KEY_LEVEL,
                MediaCodecInfo.CodecProfileLevel.AVCLevel31
            )
            runCatching {
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                )
            }
        }

        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            BridgeLog.w(LOG_TAG, "Encoder rejected strict profile/level ($e); retrying Baseline minimal config")
            val fallbackFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                VIDEO_WIDTH,
                VIDEO_HEIGHT
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
                setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SEC)
                setInteger(
                    MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
                )
            }
            codec.configure(fallbackFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }

        val surface = codec.createInputSurface()
        inputSurface = surface
        codec.start()

        createDisplaySurface(surface, mediaProjection, useCarDashboardPresentation)

        running = true
        BridgeLog.i(
            LOG_TAG,
            "Encoder active (${codec.name}) ${VIDEO_WIDTH}x${VIDEO_HEIGHT}@${VIDEO_FPS}fps ${VIDEO_BITRATE / 1000}kbps framing=${framingMode.name} H.264 Baseline"
        )

        val bufferInfo = MediaCodec.BufferInfo()
        var frameCountWindow = 0
        var bytesWindow = 0L
        var totalFrames = 0L
        var windowStartMs = System.currentTimeMillis()

        try {
            while (running && currentCoroutineContext().isActive) {
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, 25_000L)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        // No frame ready yet
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = codec.outputFormat
                        BridgeLog.i(LOG_TAG, "Encoder output format changed: $outFormat")
                        extractCsdFromFormat(outFormat)?.let { csd ->
                            cachedSpsPps = csd
                            BridgeLog.i(LOG_TAG, "Cached SPS/PPS from MediaFormat (${csd.size} B): ${csd.toHexString()}")
                            outputStream.write(csd)
                            outputStream.flush()
                        }
                    }
                    outIndex >= 0 -> {
                        val outBuffer = codec.getOutputBuffer(outIndex)
                        if (outBuffer != null && bufferInfo.size > 0) {
                            outBuffer.position(bufferInfo.offset)
                            outBuffer.limit(bufferInfo.offset + bufferInfo.size)
                            val rawNal = ByteArray(bufferInfo.size)
                            outBuffer.get(rawNal)
                            val annexB = ensureAnnexBStartCode(rawNal)

                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKeyFrame = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                            if (isConfig) {
                                cachedSpsPps = annexB
                                BridgeLog.i(LOG_TAG, "TX SPS/PPS codec config (${annexB.size} B): ${annexB.toHexString()}")
                                writePacket(outputStream, annexB, isConfig = true, presentationUs = bufferInfo.presentationTimeUs, framingMode = framingMode)
                            } else {
                                if (isKeyFrame) {
                                    val spsPps = cachedSpsPps
                                    if (spsPps != null && !startsWithSps(annexB)) {
                                        bytesWindow += writePacket(outputStream, spsPps, isConfig = true, presentationUs = bufferInfo.presentationTimeUs, framingMode = framingMode)
                                    }
                                }
                                bytesWindow += writePacket(outputStream, annexB, isConfig = false, presentationUs = bufferInfo.presentationTimeUs, framingMode = framingMode)

                                totalFrames++
                                frameCountWindow++
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)

                        val now = System.currentTimeMillis()
                        val elapsedMs = now - windowStartMs
                        if (elapsedMs >= 3_000L) {
                            val fps = (frameCountWindow * 1000f) / elapsedMs
                            val kbps = ((bytesWindow * 8L) / elapsedMs).toInt()
                            BridgeStateBus.update {
                                it.copy(fps = fps, bitrateKbps = kbps)
                            }
                            BridgeLog.d(
                                LOG_TAG,
                                "Streaming H.264: totalFrames=$totalFrames fps=${String.format(Locale.US, "%.1f", fps)} bitrate=${kbps}kbps"
                            )
                            frameCountWindow = 0
                            bytesWindow = 0L
                            windowStartMs = now
                        }
                    }
                }
            }
        } catch (e: IOException) {
            BridgeLog.w(LOG_TAG, "Video stream socket write interrupted: ${e.message}")
            throw e
        } finally {
            stopInternal()
        }
    }

    fun requestKeyFrame() {
        val codec = mediaCodec ?: return
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            codec.setParameters(params)
            BridgeLog.d(LOG_TAG, "Requested immediate H.264 IDR keyframe")
        }
    }

    private fun createAvcEncoder(): MediaCodec {
        return try {
            val codec = MediaCodec.createByCodecName(PREFERRED_ENCODER_NAME)
            BridgeLog.i(LOG_TAG, "Selected preferred software AVC encoder: $PREFERRED_ENCODER_NAME")
            codec
        } catch (e: Exception) {
            BridgeLog.w(
                LOG_TAG,
                "Preferred encoder '$PREFERRED_ENCODER_NAME' unavailable (${e.message}); falling back to createEncoderByType(video/avc)"
            )
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        }
    }

    private fun createDisplaySurface(
        surface: Surface,
        mediaProjection: MediaProjection?,
        useCarDashboardPresentation: Boolean
    ) {
        if (!useCarDashboardPresentation && mediaProjection != null) {
            BridgeLog.i(
                LOG_TAG,
                "Creating MediaProjection VirtualDisplay (${VIDEO_WIDTH}x${VIDEO_HEIGHT} @ ${VIDEO_DPI}dpi)"
            )
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "CarPlayBridgeDisplay",
                VIDEO_WIDTH,
                VIDEO_HEIGHT,
                VIDEO_DPI,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                object : VirtualDisplay.Callback() {
                    override fun onPaused() {
                        BridgeLog.w(LOG_TAG, "MediaProjection VirtualDisplay paused")
                    }

                    override fun onResumed() {
                        BridgeLog.i(LOG_TAG, "MediaProjection VirtualDisplay resumed")
                        requestKeyFrame()
                    }

                    override fun onStopped() {
                        BridgeLog.w(LOG_TAG, "MediaProjection VirtualDisplay stopped")
                        running = false
                    }
                },
                Handler(Looper.getMainLooper())
            )
        } else {
            BridgeLog.i(
                LOG_TAG,
                "Creating Car Dashboard Presentation VirtualDisplay (${VIDEO_WIDTH}x${VIDEO_HEIGHT} @ ${VIDEO_DPI}dpi)"
            )
            val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            // Use OWN_CONTENT_ONLY | PRESENTATION (never VIRTUAL_DISPLAY_FLAG_PUBLIC without MediaProjection,
            // which throws SecurityException: Requires CAPTURE_VIDEO_OUTPUT on Android 14-16).
            val vd = displayManager.createVirtualDisplay(
                "CarPlayBridgeDashboard",
                VIDEO_WIDTH,
                VIDEO_HEIGHT,
                VIDEO_DPI,
                surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
            )
            virtualDisplay = vd
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    val displayContext = ContextThemeWrapper(
                        context.createDisplayContext(vd.display),
                        R.style.Theme_CarPlayBridge
                    )
                    val pres = CarDashboardPresentation(displayContext, vd.display)
                    pres.show()
                    dashboardPresentation = pres
                    BridgeLog.i(LOG_TAG, "CarDashboardPresentation attached to 1152x432 VirtualDisplay")
                }.onFailure {
                    BridgeLog.e(LOG_TAG, "Failed to attach CarDashboardPresentation", it)
                }
            }
        }
    }

    private fun writePacket(
        outputStream: OutputStream,
        annexB: ByteArray,
        isConfig: Boolean,
        presentationUs: Long,
        framingMode: VideoFramingMode
    ): Int {
        if (framingMode == VideoFramingMode.ANNEX_B_RAW) {
            outputStream.write(annexB)
            outputStream.flush()
            return annexB.size
        }

        // AIRPLAY_128B_AVCC: 128-byte AirPlay mirror header + AVCC payload
        val payload = if (isConfig) {
            buildAvccConfigRecord(annexB) ?: annexBToAvccLengthPrefixed(annexB)
        } else {
            annexBToAvccLengthPrefixed(annexB)
        }
        val header = ByteArray(128)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(payload.size)                   // payloadSize (LE32)
        bb.putShort(if (isConfig) 1 else 0)       // payloadType: 0=video frame, 1=SPS/PPS AVCC
        bb.putShort(0)                            // flags
        bb.putLong(presentationUs * 1000L)        // timestamp (ns)
        outputStream.write(header)
        outputStream.write(payload)
        outputStream.flush()
        return header.size + payload.size
    }

    private fun splitAnnexBNals(annexB: ByteArray): List<ByteArray> {
        val nals = mutableListOf<ByteArray>()
        var i = 0
        var nalStart = -1
        while (i < annexB.size) {
            val scLen = when {
                i + 3 < annexB.size && annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() &&
                    annexB[i + 2] == 0.toByte() && annexB[i + 3] == 1.toByte() -> 4
                i + 2 < annexB.size && annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() &&
                    annexB[i + 2] == 1.toByte() -> 3
                else -> 0
            }
            if (scLen > 0) {
                if (nalStart in 0 until i) {
                    nals.add(annexB.copyOfRange(nalStart, i))
                }
                i += scLen
                nalStart = i
            } else {
                i++
            }
        }
        if (nalStart in 0 until annexB.size) {
            nals.add(annexB.copyOfRange(nalStart, annexB.size))
        }
        return nals
    }

    private fun annexBToAvccLengthPrefixed(annexB: ByteArray): ByteArray {
        val nals = splitAnnexBNals(annexB)
        val out = ByteArrayOutputStream(annexB.size + 8)
        for (nal in nals) {
            val len = nal.size
            out.write((len ushr 24) and 0xFF)
            out.write((len ushr 16) and 0xFF)
            out.write((len ushr 8) and 0xFF)
            out.write(len and 0xFF)
            out.write(nal)
        }
        return out.toByteArray()
    }

    private fun buildAvccConfigRecord(annexB: ByteArray): ByteArray? {
        val nals = splitAnnexBNals(annexB)
        val sps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 7 } ?: return null
        val pps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 8 } ?: return null
        if (sps.size < 4) return null
        val out = ByteArrayOutputStream(16 + sps.size + pps.size)
        out.write(0x01) // configurationVersion
        out.write(sps[1].toInt() and 0xFF) // AVCProfileIndication
        out.write(sps[2].toInt() and 0xFF) // profile_compatibility
        out.write(sps[3].toInt() and 0xFF) // AVCLevelIndication
        out.write(0xFF) // lengthSizeMinusOne = 3 (4-byte NAL length)
        out.write(0xE1) // numOfSequenceParameterSets = 1
        out.write((sps.size ushr 8) and 0xFF)
        out.write(sps.size and 0xFF)
        out.write(sps)
        out.write(0x01) // numOfPictureParameterSets = 1
        out.write((pps.size ushr 8) and 0xFF)
        out.write(pps.size and 0xFF)
        out.write(pps)
        return out.toByteArray()
    }

    private fun extractCsdFromFormat(format: MediaFormat): ByteArray? {
        val csd0 = format.getByteBuffer("csd-0")?.duplicate()
        val csd1 = format.getByteBuffer("csd-1")?.duplicate()
        if (csd0 == null && csd1 == null) return null

        val out = java.io.ByteArrayOutputStream()
        csd0?.let { buf ->
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            out.write(ensureAnnexBStartCode(bytes))
        }
        csd1?.let { buf ->
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            out.write(ensureAnnexBStartCode(bytes))
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    private fun ensureAnnexBStartCode(nal: ByteArray): ByteArray {
        if (nal.size >= 4 &&
            nal[0] == 0.toByte() &&
            nal[1] == 0.toByte() &&
            nal[2] == 0.toByte() &&
            nal[3] == 1.toByte()
        ) {
            return nal
        }
        if (nal.size >= 3 &&
            nal[0] == 0.toByte() &&
            nal[1] == 0.toByte() &&
            nal[2] == 1.toByte()
        ) {
            return nal
        }
        val prefixed = ByteArray(nal.size + 4)
        prefixed[0] = 0
        prefixed[1] = 0
        prefixed[2] = 0
        prefixed[3] = 1
        System.arraycopy(nal, 0, prefixed, 4, nal.size)
        return prefixed
    }

    private fun startsWithSps(annexB: ByteArray): Boolean {
        val nalOffset = when {
            annexB.size >= 5 && annexB[0] == 0.toByte() && annexB[1] == 0.toByte() &&
                annexB[2] == 0.toByte() && annexB[3] == 1.toByte() -> 4
            annexB.size >= 4 && annexB[0] == 0.toByte() && annexB[1] == 0.toByte() &&
                annexB[2] == 1.toByte() -> 3
            else -> return false
        }
        val nalType = annexB[nalOffset].toInt() and 0x1F
        return nalType == 7 // SPS
    }

    private fun stopInternal() {
        running = false
        val pres = dashboardPresentation
        dashboardPresentation = null
        if (pres != null) {
            Handler(Looper.getMainLooper()).post {
                runCatching { pres.dismiss() }
            }
        }
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { mediaCodec?.stop() }
        runCatching { mediaCodec?.release() }
        mediaCodec = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        cachedSpsPps = null
    }

    override fun close() {
        stopInternal()
        BridgeLog.i(LOG_TAG, "VideoStreamEncoder released")
    }
}
