package com.example.carplaybridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.PI
import kotlin.math.sin

/**
 * Streams 48kHz 16-bit stereo PCM audio over CarPlay Main Audio (type=100) UDP RTP
 * directly to the 7090P head unit's negotiated audio dataPort.
 *
 * Uses Android 10+ AudioPlaybackCaptureConfiguration (when MediaProjection + RECORD_AUDIO are available)
 * to capture YouTube, YouTube Music, Spotify, Live Car Radio, and navigation audio in real time.
 * Also sends a brief connection chime on start so audio routing can be verified immediately.
 */
class CarPlayAudioStreamer(
    private val context: Context,
    private val boundNetwork: BoundHeadUnitNetwork
) : Closeable {

    companion object {
        private const val LOG_TAG = "Audio"
        const val SAMPLE_RATE = 48_000
        const val CHANNELS = 2
        const val SAMPLES_PER_PACKET = 352 // LPCM fallback
        const val AAC_SAMPLES_PER_FRAME = 1024 // AAC-LC frame size (21.33 ms @ 48 kHz)
        const val BYTES_PER_FRAME = CHANNELS * 2 // 16-bit LE stereo = 4 bytes/frame
        const val PCM_PACKET_BYTES = SAMPLES_PER_PACKET * BYTES_PER_FRAME // 1408 bytes
        const val AAC_FRAME_PCM_BYTES = AAC_SAMPLES_PER_FRAME * BYTES_PER_FRAME // 4096 bytes
        const val RTP_HEADER_BYTES = 12
        const val AUDIO_FORMAT_PCM_48K_STEREO = 0x8000 // 1 << 15 (LPCM 48kHz 16-bit stereo)
        const val AUDIO_FORMAT_AAC_LC_48K_STEREO = 0x800000 // 1 << 23 (AAC-LC 48kHz stereo, advertised by 7090P)

        @Volatile
        var isLiveCaptureActive: Boolean = false
            private set

        @Volatile
        var isAudioPortOpen: Boolean = false
            private set
    }

    private var udpSocket: DatagramSocket? = null
    private var audioRecord: AudioRecord? = null
    private var streamJob: Job? = null

    @Volatile
    private var running = false

    private var seqNum = 1
    private var rtpTimestamp = 0L
    private val ssrc = 0x43504155 // "CPAU"
    private var audioKeySpec: SecretKeySpec? = null
    private var audioIvSpec: IvParameterSpec? = null
    private var continuousCtrCipher: Cipher? = null
    private var cipherMode: String = "none"
    private var didMutePhoneSpeaker = false

    fun start(
        scope: CoroutineScope,
        hostIp: String,
        audioDataPort: Int,
        mediaProjection: MediaProjection?,
        aesKey: ByteArray? = null,
        aesIv: ByteArray? = null,
        mode: String = "none"
    ) {
        stopInternal()
        running = true
        cipherMode = mode
        continuousCtrCipher = null
        when (mode) {
            "cbc_zero" -> {
                audioKeySpec = SecretKeySpec(ByteArray(16), "AES")
                audioIvSpec = IvParameterSpec(ByteArray(16))
            }
            "none" -> {
                audioKeySpec = null
                audioIvSpec = null
            }
            else -> {
                if (aesKey != null && aesIv != null) {
                    audioKeySpec = SecretKeySpec(aesKey, "AES")
                    audioIvSpec = IvParameterSpec(aesIv)
                    if (mode == "ctr_stream" || mode == "raw_ctr") {
                        continuousCtrCipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
                            init(Cipher.ENCRYPT_MODE, audioKeySpec, audioIvSpec)
                        }
                    }
                } else {
                    audioKeySpec = null
                    audioIvSpec = null
                }
            }
        }
        BridgeLog.i(LOG_TAG, "CarPlay Audio cipherMode=$cipherMode hasKey=${audioKeySpec != null} (spf=$SAMPLES_PER_PACKET)")

        streamJob = scope.launch(Dispatchers.IO) {
            try {
                val sock = DatagramSocket()
                boundNetwork.network?.bindSocket(sock)
                udpSocket = sock
                isAudioPortOpen = true
                val targetAddr = InetAddress.getByName(hostIp)

                BridgeLog.i(
                    LOG_TAG,
                    "CarPlay Audio UDP RTP streamer started -> $hostIp:$audioDataPort (${SAMPLE_RATE}Hz stereo AAC-LC, spf=$AAC_SAMPLES_PER_FRAME, projection=${mediaProjection != null})"
                )

                val aacEncoder = AacLcEncoder(SAMPLE_RATE, CHANNELS, 128_000)
                try {
                    // Send initial PT=84 Sync packet + 426ms two-tone connection chime (AAC-LC)
                    sendRtpSyncPacket(sock, targetAddr, audioDataPort, firstSync = true)
                    sendStartupChimeAac(sock, targetAddr, audioDataPort, aacEncoder)

                    val recorder = createPlaybackCaptureRecorder(mediaProjection)
                    if (recorder == null) {
                        BridgeLog.w(
                            LOG_TAG,
                            "AudioPlaybackCapture unavailable (needs MediaProjection + RECORD_AUDIO); sending AAC-LC keepalive silence"
                        )
                        val silence = ByteArray(AAC_FRAME_PCM_BYTES)
                        var packetsSent = 0L
                        val frameIntervalNs = (AAC_SAMPLES_PER_FRAME * 1_000_000_000L) / SAMPLE_RATE // 21,333,333 ns
                        var nextSendNs = System.nanoTime()
                        while (running && isActive) {
                            if (packetsSent % 47L == 0L) {
                                sendRtpSyncPacket(sock, targetAddr, audioDataPort, firstSync = false)
                            }
                            aacEncoder.encodeFrame(silence) { aacFrame ->
                                sendRtpAudioPacket(sock, targetAddr, audioDataPort, aacFrame, firstPacket = false, samplesInFrame = AAC_SAMPLES_PER_FRAME)
                                packetsSent++
                            }
                            if (packetsSent == 47L) {
                                BridgeLog.d(LOG_TAG, "CarPlay AAC-LC keepalive active ($packetsSent frames -> $hostIp:$audioDataPort)")
                            }
                            nextSendNs += frameIntervalNs
                            val waitMs = (nextSendNs - System.nanoTime()) / 1_000_000L
                            if (waitMs > 0L) kotlinx.coroutines.delay(waitMs)
                        }
                        return@launch
                    }

                    audioRecord = recorder
                    recorder.startRecording()
                    isLiveCaptureActive = true
                    mutePhoneSpeakerForBridge()
                    BridgeLog.i(LOG_TAG, "AudioPlaybackCapture LIVE (AAC-LC 48kHz) -> streaming to 7090P speakers!")

                    val pcmBuf = ByteArray(AAC_FRAME_PCM_BYTES)
                    var packetsSent = 0L
                    var nonSilentPackets = 0L
                    var lastPeak = 0
                    while (running && isActive) {
                        var offset = 0
                        while (offset < AAC_FRAME_PCM_BYTES && running && isActive) {
                            val read = recorder.read(pcmBuf, offset, AAC_FRAME_PCM_BYTES - offset)
                            if (read <= 0) break
                            offset += read
                        }
                        if (offset < AAC_FRAME_PCM_BYTES) continue

                        if (packetsSent % 24L == 0L) {
                            var peak = 0
                            var idx = 0
                            while (idx + 1 < AAC_FRAME_PCM_BYTES) {
                                val sample = (pcmBuf[idx].toInt() and 0xFF) or (pcmBuf[idx + 1].toInt() shl 8)
                                val absVal = kotlin.math.abs(sample)
                                if (absVal > peak) peak = absVal
                                idx += 32
                            }
                            lastPeak = peak
                            if (peak > 40) nonSilentPackets++
                        }

                        if (packetsSent % 47L == 0L && packetsSent > 0L) {
                            sendRtpSyncPacket(sock, targetAddr, audioDataPort, firstSync = false)
                        }

                        aacEncoder.encodeFrame(pcmBuf) { aacFrame ->
                            sendRtpAudioPacket(
                                sock = sock,
                                addr = targetAddr,
                                port = audioDataPort,
                                payload = aacFrame,
                                firstPacket = (packetsSent == 0L),
                                samplesInFrame = AAC_SAMPLES_PER_FRAME
                            )
                            packetsSent++
                            if (packetsSent % 250L == 0L) {
                                BridgeLog.d(
                                    LOG_TAG,
                                    "CarPlay AAC-LC RTP streaming: frames=$packetsSent activeWindows=$nonSilentPackets peak=$lastPeak lastBytes=${aacFrame.size} -> $hostIp:$audioDataPort"
                                )
                            }
                        }
                    }
                } finally {
                    aacEncoder.close()
                }
            } catch (e: Exception) {
                if (running) {
                    BridgeLog.w(LOG_TAG, "CarPlay Audio streamer stopped: ${e.message}")
                }
            } finally {
                stopInternal()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createPlaybackCaptureRecorder(mediaProjection: MediaProjection?): AudioRecord? {
        if (mediaProjection == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            BridgeLog.w(LOG_TAG, "RECORD_AUDIO permission not granted; cannot start AudioPlaybackCapture")
            return null
        }
        return runCatching {
            val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .addMatchingUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .build()

            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(AAC_FRAME_PCM_BYTES * 4)

            val rec = AudioRecord.Builder()
                .setAudioFormat(audioFormat)
                .setBufferSizeInBytes(minBuf)
                .setAudioPlaybackCaptureConfig(config)
                .build()

            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                null
            } else {
                rec
            }
        }.onFailure {
            BridgeLog.w(LOG_TAG, "AudioPlaybackCapture init failed: ${it.message}")
        }.getOrNull()
    }

    private fun sendStartupChimeAac(
        sock: DatagramSocket,
        addr: InetAddress,
        port: Int,
        encoder: AacLcEncoder
    ) {
        val pcm = ByteArray(AAC_FRAME_PCM_BYTES)
        val totalFrames = 20 // ~426ms
        var sampleIndex = 0
        var sentFrames = 0
        for (p in 0 until totalFrames) {
            val freq = if (p < 10) 523.25 else 659.25 // C5 -> E5 soft chime
            val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
            for (f in 0 until AAC_SAMPLES_PER_FRAME) {
                val env = if (p == 0 && f < 256) f / 256.0 else if (p == totalFrames - 1) (AAC_SAMPLES_PER_FRAME - f) / AAC_SAMPLES_PER_FRAME.toDouble() else 1.0
                val s = (sin(2.0 * PI * freq * sampleIndex / SAMPLE_RATE) * 5500.0 * env).toInt().toShort()
                bb.putShort(s) // Left
                bb.putShort(s) // Right
                sampleIndex++
            }
            encoder.encodeFrame(pcm) { aacFrame ->
                sendRtpAudioPacket(sock, addr, port, aacFrame, firstPacket = (sentFrames == 0), samplesInFrame = AAC_SAMPLES_PER_FRAME)
                sentFrames++
            }
            Thread.sleep(20L)
        }
        BridgeLog.i(LOG_TAG, "Sent CarPlay AAC-LC startup chime ($sentFrames RTP frames -> ${addr.hostAddress}:$port)")
    }

    private fun sendRtpSyncPacket(
        sock: DatagramSocket,
        addr: InetAddress,
        port: Int,
        firstSync: Boolean
    ) {
        val pkt = ByteArray(20)
        pkt[0] = (if (firstSync) 0x90 else 0x80).toByte()
        pkt[1] = 0xD4.toByte() // PT=84 (AirPlay Sync) with marker bit
        pkt[2] = 0x00
        pkt[3] = 0x07
        val tsNow = rtpTimestamp
        val tsMinusLatency = (tsNow - 11025L).coerceAtLeast(0L)
        val bb = ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(4, tsMinusLatency.toInt())
        val nowMs = System.currentTimeMillis()
        val ntpSec = (nowMs / 1000L) + 2208988800L
        val ntpFrac = ((nowMs % 1000L) * 0x1_0000_0000L) / 1000L
        bb.putInt(8, ntpSec.toInt())
        bb.putInt(12, ntpFrac.toInt())
        bb.putInt(16, tsNow.toInt())
        sock.send(DatagramPacket(pkt, pkt.size, addr, port))
    }

    private fun sendRtpAudioPacket(
        sock: DatagramSocket,
        addr: InetAddress,
        port: Int,
        payload: ByteArray,
        firstPacket: Boolean,
        samplesInFrame: Int = AAC_SAMPLES_PER_FRAME
    ) {
        val packet = ByteArray(RTP_HEADER_BYTES + payload.size)
        packet[0] = 0x80.toByte() // V=2, P=0, X=0, CC=0
        packet[1] = (if (firstPacket) 0xE0 else 0x60).toByte() // M + PT=96 (dynamic audio)
        val seq = seqNum++ and 0xFFFF
        packet[2] = ((seq ushr 8) and 0xFF).toByte()
        packet[3] = (seq and 0xFF).toByte()

        val ts = rtpTimestamp
        rtpTimestamp += samplesInFrame
        packet[4] = ((ts ushr 24) and 0xFF).toByte()
        packet[5] = ((ts ushr 16) and 0xFF).toByte()
        packet[6] = ((ts ushr 8) and 0xFF).toByte()
        packet[7] = (ts and 0xFF).toByte()

        packet[8] = ((ssrc ushr 24) and 0xFF).toByte()
        packet[9] = ((ssrc ushr 16) and 0xFF).toByte()
        packet[10] = ((ssrc ushr 8) and 0xFF).toByte()
        packet[11] = (ssrc and 0xFF).toByte()

        val keySpec = audioKeySpec
        val ivSpec = audioIvSpec
        val contCipher = continuousCtrCipher
        val encrypted = if (contCipher != null) {
            contCipher.update(payload) ?: payload
        } else if (keySpec != null && ivSpec != null) {
            when (cipherMode) {
                "ctr_pkt" -> {
                    val c = Cipher.getInstance("AES/CTR/NoPadding")
                    c.init(Cipher.ENCRYPT_MODE, keySpec, ivSpec)
                    c.doFinal(payload)
                }
                else -> {
                    val fullBlocksLen = (payload.size / 16) * 16
                    val out = payload.copyOf()
                    if (fullBlocksLen > 0) {
                        val c = Cipher.getInstance("AES/CBC/NoPadding")
                        c.init(Cipher.ENCRYPT_MODE, keySpec, ivSpec)
                        val encBlocks = c.doFinal(payload, 0, fullBlocksLen)
                        System.arraycopy(encBlocks, 0, out, 0, fullBlocksLen)
                    }
                    out
                }
            }
        } else {
            payload
        }
        System.arraycopy(encrypted, 0, packet, RTP_HEADER_BYTES, encrypted.size)
        sock.send(DatagramPacket(packet, packet.size, addr, port))
    }

    private class AacLcEncoder(
        private val sampleRate: Int,
        private val channels: Int,
        bitRate: Int
    ) : Closeable {
        private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        private val bufferInfo = MediaCodec.BufferInfo()
        private var totalSamples = 0L

        init {
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AAC_FRAME_PCM_BYTES * 2)
            }
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        }

        fun encodeFrame(pcmBytes: ByteArray, onFrame: (ByteArray) -> Unit) {
            val inIdx = codec.dequeueInputBuffer(10_000L)
            if (inIdx >= 0) {
                val inBuf = codec.getInputBuffer(inIdx)
                if (inBuf != null) {
                    inBuf.clear()
                    inBuf.put(pcmBytes)
                    val ptsUs = (totalSamples * 1_000_000L) / sampleRate
                    val samples = pcmBytes.size / (channels * 2)
                    totalSamples += samples
                    codec.queueInputBuffer(inIdx, 0, pcmBytes.size, ptsUs, 0)
                } else {
                    codec.queueInputBuffer(inIdx, 0, 0, 0, 0)
                }
            }

            while (true) {
                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 0L)
                if (outIdx < 0) break
                try {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (outBuf != null && bufferInfo.size > 0 && !isConfig) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        val frame = ByteArray(bufferInfo.size)
                        outBuf.get(frame)
                        onFrame(frame)
                    }
                } finally {
                    codec.releaseOutputBuffer(outIdx, false)
                }
            }
        }

        override fun close() {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    private fun mutePhoneSpeakerForBridge() {
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (!am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
                didMutePhoneSpeaker = true
                BridgeLog.i(LOG_TAG, "Muted phone STREAM_MUSIC speaker while CarPlay AAC-LC audio is active")
            }
        }.onFailure {
            BridgeLog.w(LOG_TAG, "Could not mute phone speaker: ${it.message}")
        }
    }

    private fun restorePhoneSpeakerVolume() {
        if (!didMutePhoneSpeaker) return
        didMutePhoneSpeaker = false
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
            BridgeLog.i(LOG_TAG, "Restored phone STREAM_MUSIC speaker volume")
        }
    }

    private fun stopInternal() {
        running = false
        isLiveCaptureActive = false
        isAudioPortOpen = false
        restorePhoneSpeakerVolume()
        streamJob?.cancel()
        streamJob = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { udpSocket?.close() }
        udpSocket = null
    }

    override fun close() {
        stopInternal()
        BridgeLog.i(LOG_TAG, "CarPlayAudioStreamer released")
    }
}
