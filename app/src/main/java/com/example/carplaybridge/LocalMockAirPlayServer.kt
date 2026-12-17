package com.example.carplaybridge

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * In-process loopback mock of the 7090P airplayd receiver (127.0.0.1) so we can verify
 * CarPlayRtspSession + VirtualDisplay + CarDashboardPresentation + MediaCodec (c2.android.avc.encoder)
 * + HID touch decoding on the phone even when the physical 7090P head unit is not nearby.
 */
class LocalMockAirPlayServer : Closeable {

    companion object {
        private const val LOG_TAG = "Mock7090P"
    }

    private var controlServer: ServerSocket? = null
    private var videoServer: ServerSocket? = null
    private var hidServer: ServerSocket? = null

    private var jobs = mutableListOf<Job>()

    var controlPort: Int = 0
        private set
    var videoPort: Int = 0
        private set
    var hidPort: Int = 0
        private set

    fun start(scope: CoroutineScope) {
        val loopback = InetAddress.getByName("127.0.0.1")
        val cSock = ServerSocket(0, 4, loopback)
        val vSock = ServerSocket(0, 4, loopback)
        val hSock = ServerSocket(0, 4, loopback)
        controlServer = cSock
        videoServer = vSock
        hidServer = hSock
        controlPort = cSock.localPort
        videoPort = vSock.localPort
        hidPort = hSock.localPort

        BridgeLog.i(
            LOG_TAG,
            "Loopback airplayd mock listening on 127.0.0.1 control=$controlPort video=$videoPort hid=$hidPort"
        )

        jobs += scope.launch(Dispatchers.IO) { runControlLoop(cSock) }
        jobs += scope.launch(Dispatchers.IO) { runVideoSinkLoop(vSock) }
        jobs += scope.launch(Dispatchers.IO) { runHidEmitterLoop(hSock) }
    }

    private suspend fun runControlLoop(server: ServerSocket) {
        try {
            val client = server.accept()
            client.use { sock ->
                val ins = BufferedInputStream(sock.getInputStream())
                val out = sock.getOutputStream()
                while (true) {
                    val headerRaw = ByteArrayOutputStream()
                    var matched = 0
                    while (true) {
                        val b = ins.read()
                        if (b == -1) return
                        headerRaw.write(b)
                        matched = when {
                            (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                            (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                            else -> if (b == '\r'.code) 1 else 0
                        }
                        if (matched == 4) break
                    }

                    val headerText = headerRaw.toString(StandardCharsets.UTF_8.name())
                    val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
                    val reqLine = lines.firstOrNull().orEmpty()
                    val cseq = lines.firstOrNull { it.startsWith("CSeq:", ignoreCase = true) }
                        ?.substringAfter(':')?.trim() ?: "1"
                    val contentLen = lines.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                        ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0

                    if (contentLen > 0) {
                        val body = ByteArray(contentLen)
                        var read = 0
                        while (read < contentLen) {
                            val n = ins.read(body, read, contentLen - read)
                            if (n <= 0) break
                            read += n
                        }
                    }

                    val respBody: ByteArray
                    val respContentType: String?
                    when {
                        reqLine.contains("/info") -> {
                            respContentType = "application/x-apple-plist+xml"
                            respBody = """
                                <?xml version="1.0" encoding="UTF-8"?>
                                <plist version="1.0"><dict>
                                    <key>widthPixels</key><integer>1152</integer>
                                    <key>heightPixels</key><integer>432</integer>
                                    <key>maxFPS</key><integer>30</integer>
                                </dict></plist>
                            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
                        }
                        reqLine.contains("/pair-setup") || reqLine.contains("/pair-verify") -> {
                            respContentType = "application/octet-stream"
                            respBody = byteArrayOf(0x06, 0x01, 0x02) // kTLVType_State = M2
                        }
                        reqLine.contains("/setup") -> {
                            respContentType = "application/x-apple-plist+xml"
                            respBody = """
                                <?xml version="1.0" encoding="UTF-8"?>
                                <plist version="1.0"><dict>
                                    <key>dataPort</key><integer>$videoPort</integer>
                                    <key>eventPort</key><integer>$hidPort</integer>
                                    <key>hidPort</key><integer>$hidPort</integer>
                                </dict></plist>
                            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
                        }
                        else -> {
                            respContentType = null
                            respBody = ByteArray(0)
                        }
                    }

                    val respHeaders = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("CSeq: $cseq\r\n")
                        if (respContentType != null) {
                            append("Content-Type: $respContentType\r\n")
                        }
                        append("Content-Length: ${respBody.size}\r\n\r\n")
                    }
                    out.write(respHeaders.toByteArray(StandardCharsets.UTF_8))
                    if (respBody.isNotEmpty()) out.write(respBody)
                    out.flush()
                }
            }
        } catch (e: Exception) {
            BridgeLog.d(LOG_TAG, "Mock control loop stopped: ${e.message}")
        }
    }

    private suspend fun runVideoSinkLoop(server: ServerSocket) {
        try {
            val client = server.accept()
            client.use { sock ->
                val ins = sock.getInputStream()
                val buf = ByteArray(16 * 1024)
                var totalBytes = 0L
                var spsCount = 0
                var ppsCount = 0
                var idrCount = 0
                var lastReportMs = System.currentTimeMillis()

                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    totalBytes += n
                    // Scan Annex-B start codes to confirm real H.264 NAL units arrived
                    for (i in 0 until n - 4) {
                        if (buf[i] == 0.toByte() && buf[i + 1] == 0.toByte() &&
                            buf[i + 2] == 0.toByte() && buf[i + 3] == 1.toByte()
                        ) {
                            when (buf[i + 4].toInt() and 0x1F) {
                                7 -> spsCount++
                                8 -> ppsCount++
                                5 -> idrCount++
                            }
                        }
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastReportMs >= 2_000L) {
                        BridgeLog.i(
                            LOG_TAG,
                            "Video sink verified: totalBytes=$totalBytes SPS=$spsCount PPS=$ppsCount IDR=$idrCount"
                        )
                        lastReportMs = now
                    }
                }
            }
        } catch (e: Exception) {
            BridgeLog.d(LOG_TAG, "Mock video sink stopped: ${e.message}")
        }
    }

    private suspend fun runHidEmitterLoop(server: ServerSocket) {
        try {
            val client = server.accept()
            client.use { sock ->
                val out = sock.getOutputStream()
                delay(1_200L)
                // Emit synthetic CarPlay HID touch sequence (DOWN -> MOVE -> UP) at center of 1152x432
                val frames = listOf(
                    buildHidFrame(tipDown = true, x = 576, y = 216),
                    buildHidFrame(tipDown = true, x = 620, y = 216),
                    buildHidFrame(tipDown = false, x = 620, y = 216)
                )
                for (f in frames) {
                    out.write(f)
                    out.flush()
                    delay(100L)
                }
                BridgeLog.i(LOG_TAG, "Emitted synthetic HID touch test sequence (DOWN/MOVE/UP)")
                while (true) {
                    delay(1_000L)
                }
            }
        } catch (e: Exception) {
            BridgeLog.d(LOG_TAG, "Mock HID emitter stopped: ${e.message}")
        }
    }

    private fun buildHidFrame(tipDown: Boolean, x: Int, y: Int): ByteArray {
        val bb = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(if (tipDown) 0x01.toByte() else 0x00.toByte())
        bb.putShort(x.toShort())
        bb.putShort(y.toShort())
        return bb.array()
    }

    override fun close() {
        jobs.forEach { it.cancel() }
        jobs.clear()
        runCatching { controlServer?.close() }
        runCatching { videoServer?.close() }
        runCatching { hidServer?.close() }
        controlServer = null
        videoServer = null
        hidServer = null
    }
}
