package com.example.carplaybridge

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.UUID

data class CarPlayNegotiatedSession(
    val host: String,
    val controlPort: Int,
    val videoDataPort: Int,
    val eventPort: Int?,
    val hidPort: Int?,
    val width: Int = VideoStreamEncoder.VIDEO_WIDTH,
    val height: Int = VideoStreamEncoder.VIDEO_HEIGHT
)

data class HttpRtspResponse(
    val statusLine: String,
    val statusCode: Int,
    val headers: Map<String, String>,
    val body: ByteArray
)

class CarPlayRtspSession(
    private val boundNetwork: BoundHeadUnitNetwork,
    private val onTouchEvent: (CarPlayTouchEvent) -> Unit
) : Closeable {

    companion object {
        private const val LOG_TAG = "RTSP"
        const val DEFAULT_AIRPLAY_PORT = 7000
        private val FALLBACK_PORTS = intArrayOf(7000, 7001, 7100, 5000, 47000)
        private const val MDNS_GROUP = "224.0.0.251"
        private const val MDNS_PORT = 5353
        private const val CONNECT_TIMEOUT_MS = 4_000
        private const val READ_TIMEOUT_MS = 6_000
    }

    private var controlSocket: Socket? = null
    private var controlIn: BufferedInputStream? = null
    private var controlOut: OutputStream? = null
    private var hidSocket: Socket? = null

    private var feedbackJob: Job? = null
    private var hidListenerJob: Job? = null

    private var cseq: Int = 1
    private val sessionId: String = UUID.randomUUID().toString().uppercase()
    private val deviceId: String = "AA:BB:CC:DD:EE:FF"
    private val rtspLock = Any()
    private var protocolVersion: String = "HTTP/1.1"
    private var activeHostIp: String = boundNetwork.gatewayIp
    private var activeControlPort: Int = DEFAULT_AIRPLAY_PORT

    /**
     * Discovers airplayd via mDNS (_airplay._tcp) and port probing on 192.168.43.1,
     * then executes GET /info, POST /pair-setup, POST /pair-verify, POST /setup, and POST /record.
     */
    suspend fun negotiateSession(
        scope: CoroutineScope,
        hostIp: String = boundNetwork.gatewayIp,
        preferredPort: Int? = null
    ): CarPlayNegotiatedSession = withContext(Dispatchers.IO) {
        activeHostIp = hostIp
        val mdnsPort = if (preferredPort == null && boundNetwork.network != null) {
            probeMdnsAirPlayService()
        } else {
            null
        }
        val portsToTry = LinkedHashSet<Int>().apply {
            if (preferredPort != null && preferredPort in 1..65535) add(preferredPort)
            if (mdnsPort != null && mdnsPort in 1..65535) add(mdnsPort)
            FALLBACK_PORTS.forEach { add(it) }
        }

        val activePort = connectControlSocket(hostIp, portsToTry.toList())
        activeControlPort = activePort
        BridgeLog.i(LOG_TAG, "Connected to airplayd control endpoint at $hostIp:$activePort")

        // 1. GET /info (auto-switches from HTTP/1.1 to RTSP/1.0 if airplayd rejects HTTP/1.1)
        var infoResp = sendRequest(
            method = "GET",
            path = "/info",
            contentType = null,
            body = ByteArray(0)
        )
        if (infoResp.statusCode == 400 || infoResp.statusCode == 505) {
            BridgeLog.w(LOG_TAG, "airplayd returned ${infoResp.statusCode} to HTTP/1.1 -> switching to RTSP/1.0")
            protocolVersion = "RTSP/1.0"
            reconnectControlSocket(hostIp, activePort)
            infoResp = sendRequest(
                method = "GET",
                path = "/info",
                contentType = null,
                body = ByteArray(0)
            )
        }
        val infoSummary = extractKeyValuesFromBody(infoResp.body)
        BridgeLog.i(LOG_TAG, "GET /info parsed fields: $infoSummary")

        // 2. POST /pair-setup (HAP TLV8 M1 probe)
        val pairSetupM1 = buildTlv8(
            0x06 to byteArrayOf(0x01), // kTLVType_State = M1
            0x00 to byteArrayOf(0x00)  // kTLVType_Method = Pair Setup
        )
        val pairSetupResp = sendRequest(
            method = "POST",
            path = "/pair-setup",
            contentType = "application/octet-stream",
            body = pairSetupM1
        )
        logTlv8IfPresent("pair-setup", pairSetupResp.body)

        // 3. POST /pair-verify (ephemeral 32-byte key + TLV8 M1)
        val ephemeralKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val pairVerifyM1 = buildTlv8(
            0x06 to byteArrayOf(0x01), // kTLVType_State = M1
            0x03 to ephemeralKey       // kTLVType_PublicKey
        )
        val pairVerifyResp = sendRequest(
            method = "POST",
            path = "/pair-verify",
            contentType = "application/octet-stream",
            body = pairVerifyM1
        )
        logTlv8IfPresent("pair-verify", pairVerifyResp.body)

        // 4. POST /setup (Phase 1: session + HID descriptor; Phase 2: 1152x432 H.264 main video stream)
        val setupSessionXml = buildSessionSetupPlist()
        val setupSessionResp = sendRequest(
            method = "POST",
            path = "/setup",
            contentType = "application/x-apple-plist+xml",
            body = setupSessionXml.toByteArray(StandardCharsets.UTF_8)
        )
        val sessionFields = extractKeyValuesFromBody(setupSessionResp.body)
        BridgeLog.i(LOG_TAG, "POST /setup (session) parsed fields: $sessionFields")

        val setupStreamXml = buildVideoStreamSetupPlist(
            width = VideoStreamEncoder.VIDEO_WIDTH,
            height = VideoStreamEncoder.VIDEO_HEIGHT,
            fps = VideoStreamEncoder.VIDEO_FPS
        )
        val setupStreamResp = sendRequest(
            method = "POST",
            path = "/setup",
            contentType = "application/x-apple-plist+xml",
            body = setupStreamXml.toByteArray(StandardCharsets.UTF_8)
        )
        val streamFields = extractKeyValuesFromBody(setupStreamResp.body)
        BridgeLog.i(LOG_TAG, "POST /setup (video stream) parsed fields: $streamFields")

        val mergedFields = sessionFields + streamFields
        val negotiatedVideoPort = mergedFields["dataPort"]
            ?: mergedFields["videoPort"]
            ?: mergedFields["streamPort"]
            ?: (activePort + 1)
        val negotiatedEventPort = mergedFields["eventPort"]
        val negotiatedHidPort = mergedFields["hidPort"] ?: mergedFields["controlPort"] ?: negotiatedEventPort

        // 5. POST /record
        val recordResp = sendRequest(
            method = "POST",
            path = "/record",
            contentType = null,
            body = ByteArray(0)
        )
        BridgeLog.i(LOG_TAG, "POST /record status=${recordResp.statusCode} (${recordResp.statusLine})")

        val negotiated = CarPlayNegotiatedSession(
            host = hostIp,
            controlPort = activePort,
            videoDataPort = negotiatedVideoPort,
            eventPort = negotiatedEventPort,
            hidPort = negotiatedHidPort,
            width = VideoStreamEncoder.VIDEO_WIDTH,
            height = VideoStreamEncoder.VIDEO_HEIGHT
        )

        startFeedbackKeepalive(scope)
        if (negotiatedHidPort != null && negotiatedHidPort in 1..65535) {
            startHidTouchListener(scope, hostIp, negotiatedHidPort)
        }

        negotiated
    }

    /**
     * Opens a TCP socket to the negotiated CarPlay video data port using the Wi-Fi bound SocketFactory.
     */
    suspend fun openVideoStreamSocket(hostIp: String, videoPort: Int): Socket =
        withContext(Dispatchers.IO) {
            BridgeLog.i(LOG_TAG, "Opening TCP video stream socket to $hostIp:$videoPort via bound SoftAP SocketFactory")
            val sock = boundNetwork.socketFactory.createSocket()
            sock.tcpNoDelay = true
            sock.sendBufferSize = 256 * 1024
            sock.connect(InetSocketAddress(hostIp, videoPort), CONNECT_TIMEOUT_MS)
            BridgeLog.i(LOG_TAG, "Video TCP socket connected: local=${sock.localSocketAddress} remote=${sock.remoteSocketAddress}")
            sock
        }

    private fun connectControlSocket(hostIp: String, candidatePorts: List<Int>): Int {
        var lastError: Exception? = null
        for (port in candidatePorts) {
            try {
                BridgeLog.i(LOG_TAG, "Probing airplayd TCP endpoint $hostIp:$port ...")
                val sock = boundNetwork.socketFactory.createSocket()
                sock.tcpNoDelay = true
                sock.soTimeout = READ_TIMEOUT_MS
                sock.connect(InetSocketAddress(hostIp, port), CONNECT_TIMEOUT_MS)
                controlSocket = sock
                controlIn = BufferedInputStream(sock.getInputStream())
                controlOut = sock.getOutputStream()
                return port
            } catch (e: Exception) {
                lastError = e
                BridgeLog.d(LOG_TAG, "Port $hostIp:$port unavailable: ${e.message}")
            }
        }
        throw IOException("Failed to connect to airplayd on $hostIp (tried ports $candidatePorts)", lastError)
    }

    /**
     * Sends a raw mDNS PTR query for _airplay._tcp.local bound to the SoftAP network interface.
     * Returns the advertised SRV port if discovered within 2.5 seconds.
     */
    private fun probeMdnsAirPlayService(): Int? {
        val activeNet = boundNetwork.network ?: return null
        BridgeLog.i(LOG_TAG, "Sending mDNS query for _airplay._tcp.local on bound Wi-Fi network")
        var udp: DatagramSocket? = null
        return try {
            udp = DatagramSocket()
            activeNet.bindSocket(udp)
            udp.soTimeout = 2_200

            val query = buildMdnsPtrQuery("_airplay._tcp.local")
            val groupAddr = InetAddress.getByName(MDNS_GROUP)
            udp.send(DatagramPacket(query, query.size, groupAddr, MDNS_PORT))

            val rxBuf = ByteArray(2048)
            val rxPacket = DatagramPacket(rxBuf, rxBuf.size)
            val deadline = System.currentTimeMillis() + 2_200L
            while (System.currentTimeMillis() < deadline) {
                try {
                    udp.receive(rxPacket)
                    val payload = rxPacket.data.copyOf(rxPacket.length)
                    BridgeLog.i(
                        LOG_TAG,
                        "mDNS RX from ${rxPacket.address.hostAddress}:${rxPacket.port} (${payload.size} B) ASCII=${payload.toPrintableAscii()}"
                    )
                    val srvPort = parseMdnsSrvPort(payload)
                    if (srvPort != null) {
                        BridgeLog.i(LOG_TAG, "mDNS discovered _airplay._tcp SRV port=$srvPort")
                        return srvPort
                    }
                } catch (_: IOException) {
                    break
                }
            }
            BridgeLog.d(LOG_TAG, "No mDNS SRV response within timeout; falling back to direct port probe ($DEFAULT_AIRPLAY_PORT)")
            null
        } catch (e: Exception) {
            BridgeLog.w(LOG_TAG, "mDNS probe skipped/failed: ${e.message}")
            null
        } finally {
            runCatching { udp?.close() }
        }
    }

    private fun buildMdnsPtrQuery(serviceName: String): ByteArray {
        val out = ByteArrayOutputStream()
        // DNS Header: ID=0, Flags=0, QDCOUNT=1, ANCOUNT=0, NSCOUNT=0, ARCOUNT=0
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        serviceName.split('.').forEach { label ->
            val bytes = label.toByteArray(StandardCharsets.UTF_8)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0x00) // terminator
        // QTYPE = PTR (12), QCLASS = IN (1)
        out.write(byteArrayOf(0x00, 0x0C, 0x00, 0x01))
        return out.toByteArray()
    }

    private fun parseMdnsSrvPort(packet: ByteArray): Int? {
        if (packet.size < 12) return null
        val qdCount = readU16BE(packet, 4)
        val anCount = readU16BE(packet, 6)
        val nsCount = readU16BE(packet, 8)
        val arCount = readU16BE(packet, 10)
        var offset = 12

        // Skip questions
        repeat(qdCount) {
            offset = skipDnsName(packet, offset) + 4
            if (offset > packet.size) return null
        }

        // Inspect answer + additional records for SRV (type 33)
        repeat(anCount + nsCount + arCount) {
            offset = skipDnsName(packet, offset)
            if (offset + 10 > packet.size) return null
            val rrType = readU16BE(packet, offset)
            val rdLength = readU16BE(packet, offset + 8)
            val rdataStart = offset + 10
            if (rdataStart + rdLength > packet.size) return null
            if (rrType == 33 && rdLength >= 6) {
                // SRV RDATA: priority(2), weight(2), port(2), target(...)
                return readU16BE(packet, rdataStart + 4)
            }
            offset = rdataStart + rdLength
        }
        return null
    }

    private fun skipDnsName(packet: ByteArray, start: Int): Int {
        var pos = start
        while (pos < packet.size) {
            val len = packet[pos].toInt() and 0xFF
            if (len == 0) return pos + 1
            if ((len and 0xC0) == 0xC0) return pos + 2
            pos += 1 + len
        }
        return packet.size
    }

    private fun reconnectControlSocket(hostIp: String, port: Int) {
        runCatching { controlIn?.close() }
        runCatching { controlOut?.close() }
        runCatching { controlSocket?.close() }
        connectControlSocket(hostIp, listOf(port))
    }

    private fun sendRequest(
        method: String,
        path: String,
        contentType: String?,
        body: ByteArray
    ): HttpRtspResponse = synchronized(rtspLock) {
        val out = controlOut ?: throw IOException("RTSP control OutputStream not open")
        val ins = controlIn ?: throw IOException("RTSP control InputStream not open")

        val currentSeq = cseq++
        val requestTarget = if (protocolVersion == "RTSP/1.0") {
            "rtsp://$activeHostIp:$activeControlPort$path"
        } else {
            path
        }
        val headerBuilder = StringBuilder()
        headerBuilder.append("$method $requestTarget $protocolVersion\r\n")
        headerBuilder.append("CSeq: $currentSeq\r\n")
        headerBuilder.append("User-Agent: AirPlay/320.20\r\n")
        headerBuilder.append("X-Apple-Device-ID: $deviceId\r\n")
        headerBuilder.append("X-Apple-Session-ID: $sessionId\r\n")
        if (contentType != null) {
            headerBuilder.append("Content-Type: $contentType\r\n")
        }
        headerBuilder.append("Content-Length: ${body.size}\r\n")
        headerBuilder.append("\r\n")

        val headerBytes = headerBuilder.toString().toByteArray(StandardCharsets.UTF_8)
        BridgeLog.i(
            LOG_TAG,
            "TX #$currentSeq $method $path (body=${body.size} B)\n${headerBuilder.toString().trimEnd()}"
        )
        if (body.isNotEmpty()) {
            val previewLen = body.size.coerceAtMost(256)
            BridgeLog.d(
                LOG_TAG,
                "TX #$currentSeq BODY HEX ($previewLen/${body.size} B): ${body.toHexString(0, previewLen)}"
            )
        }

        out.write(headerBytes)
        if (body.isNotEmpty()) {
            out.write(body)
        }
        out.flush()

        val response = readHttpRtspResponse(ins)
        BridgeLog.i(
            LOG_TAG,
            "RX #$currentSeq ${response.statusLine} | headers=${response.headers} | body=${response.body.size} B"
        )
        if (response.body.isNotEmpty()) {
            val previewLen = response.body.size.coerceAtMost(384)
            BridgeLog.d(
                LOG_TAG,
                "RX #$currentSeq BODY HEX ($previewLen/${response.body.size} B): ${response.body.toHexString(0, previewLen)}"
            )
            BridgeLog.d(
                LOG_TAG,
                "RX #$currentSeq BODY ASCII: ${response.body.toPrintableAscii(0, previewLen)}"
            )
        }
        response
    }

    private fun readHttpRtspResponse(ins: InputStream): HttpRtspResponse {
        val headerRaw = ByteArrayOutputStream()
        var matched = 0
        while (true) {
            val b = ins.read()
            if (b == -1) {
                if (headerRaw.size() == 0) {
                    throw IOException("airplayd closed control socket (EOF)")
                }
                break
            }
            headerRaw.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                else -> if (b == '\r'.code) 1 else 0
            }
            if (matched == 4) break
            if (headerRaw.size() > 32 * 1024) {
                throw IOException("HTTP/RTSP header exceeded 32 KB limit")
            }
        }

        val headerText = headerRaw.toString(StandardCharsets.UTF_8.name())
        val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
        val statusLine = lines.firstOrNull() ?: "HTTP/1.1 000 Empty"
        val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1

        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx > 0) {
                val key = lines[i].substring(0, idx).trim().lowercase()
                val value = lines[i].substring(idx + 1).trim()
                headers[key] = value
            }
        }

        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (contentLength > 0) {
            val buf = ByteArray(contentLength)
            var totalRead = 0
            while (totalRead < contentLength) {
                val n = ins.read(buf, totalRead, contentLength - totalRead)
                if (n <= 0) break
                totalRead += n
            }
            if (totalRead == contentLength) buf else buf.copyOf(totalRead)
        } else {
            ByteArray(0)
        }

        return HttpRtspResponse(statusLine, statusCode, headers, body)
    }

    private fun buildSessionSetupPlist(): String {
        return """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0">
            <dict>
                <key>deviceID</key>
                <string>$deviceId</string>
                <key>sessionUUID</key>
                <string>$sessionId</string>
                <key>timingProtocol</key>
                <string>None</string>
                <key>name</key>
                <string>CarPlayBridge</string>
                <key>model</key>
                <string>Android16</string>
                <key>hidDevices</key>
                <array>
                    <dict>
                        <key>name</key>
                        <string>CarPlayTouchscreen</string>
                        <key>hidProductID</key>
                        <integer>1</integer>
                        <key>hidVendorID</key>
                        <integer>1452</integer>
                        <key>widthPixels</key>
                        <integer>${VideoStreamEncoder.VIDEO_WIDTH}</integer>
                        <key>heightPixels</key>
                        <integer>${VideoStreamEncoder.VIDEO_HEIGHT}</integer>
                    </dict>
                </array>
            </dict>
            </plist>
        """.trimIndent()
    }

    private fun buildVideoStreamSetupPlist(width: Int, height: Int, fps: Int): String {
        return """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0">
            <dict>
                <key>streams</key>
                <array>
                    <dict>
                        <key>type</key>
                        <integer>110</integer>
                        <key>streamConnectionID</key>
                        <integer>1</integer>
                        <key>widthPixels</key>
                        <integer>$width</integer>
                        <key>heightPixels</key>
                        <integer>$height</integer>
                        <key>maxFPS</key>
                        <integer>$fps</integer>
                        <key>fps</key>
                        <integer>$fps</integer>
                        <key>videoCodec</key>
                        <string>h264</string>
                    </dict>
                </array>
            </dict>
            </plist>
        """.trimIndent()
    }

    /**
     * Extracts integer port/dimension fields from either XML plist or binary plist (bplist00)
     * responses returned by airplayd.
     */
    private fun extractKeyValuesFromBody(body: ByteArray): Map<String, Int> {
        if (body.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, Int>()

        // 1. Check XML plist format
        val asText = String(body, StandardCharsets.UTF_8)
        if (asText.contains("<plist") || asText.contains("<key>")) {
            val regex = Regex("""<key>\s*([^<]+)\s*</key>\s*<integer>\s*(-?\d+)\s*</integer>""")
            regex.findAll(asText).forEach { match ->
                val key = match.groupValues[1].trim()
                val value = match.groupValues[2].toIntOrNull()
                if (value != null) {
                    result[key] = value
                }
            }
            return result
        }

        // 2. Check binary plist (bplist00)
        if (body.size >= 40 &&
            body[0] == 'b'.code.toByte() &&
            body[1] == 'p'.code.toByte() &&
            body[2] == 'l'.code.toByte() &&
            body[3] == 'i'.code.toByte()
        ) {
            runCatching {
                val parsed = MinimalBinaryPlistParser.parseIntFields(body)
                result.putAll(parsed)
            }.onFailure {
                BridgeLog.w(LOG_TAG, "bplist00 parse warning: ${it.message}")
            }
        }
        return result
    }

    private fun startFeedbackKeepalive(scope: CoroutineScope) {
        feedbackJob?.cancel()
        feedbackJob = scope.launch(Dispatchers.IO) {
            BridgeLog.i(LOG_TAG, "Starting periodic POST /feedback keepalive loop (every 2000ms)")
            while (isActive) {
                delay(2_000L)
                try {
                    sendRequest(
                        method = "POST",
                        path = "/feedback",
                        contentType = null,
                        body = ByteArray(0)
                    )
                } catch (e: Exception) {
                    BridgeLog.w(LOG_TAG, "POST /feedback keepalive ended: ${e.message}")
                    break
                }
            }
        }
    }

    /**
     * Connects to the negotiated CarPlay HID/event port (when available) and parses incoming
     * touch down/move/up coordinates in 1152x432 space, forwarding them to TouchAccessibilityService.
     */
    private fun startHidTouchListener(scope: CoroutineScope, hostIp: String, hidPort: Int) {
        hidListenerJob?.cancel()
        hidListenerJob = scope.launch(Dispatchers.IO) {
            try {
                BridgeLog.i(LOG_TAG, "Connecting HID/Event touch channel at $hostIp:$hidPort")
                val sock = boundNetwork.socketFactory.createSocket()
                sock.tcpNoDelay = true
                sock.connect(InetSocketAddress(hostIp, hidPort), CONNECT_TIMEOUT_MS)
                hidSocket = sock
                val ins = sock.getInputStream()
                val buf = ByteArray(1024)
                var wasTouching = false

                while (isActive) {
                    val read = ins.read(buf)
                    if (read <= 0) break
                    val frame = buf.copyOf(read)
                    BridgeLog.d(LOG_TAG, "HID RX ($read B): ${frame.toHexString()}")

                    val touch = parseHidTouchFrame(frame, wasTouching)
                    if (touch != null) {
                        wasTouching = (touch.action == TouchAction.DOWN || touch.action == TouchAction.MOVE)
                        onTouchEvent(touch)
                    }
                }
            } catch (e: Exception) {
                BridgeLog.w(LOG_TAG, "HID touch channel closed/unavailable on port $hidPort: ${e.message}")
            }
        }
    }

    /**
     * Decodes standard 5-to-8 byte USB HID absolute digitizer reports (tip switch + LE16 X + LE16 Y)
     * as well as textual/ASCII coordinate test frames (`T,<action>,<x>,<y>`).
     */
    private fun parseHidTouchFrame(frame: ByteArray, wasTouching: Boolean): CarPlayTouchEvent? {
        // Optional plain-text test framing: "T,DOWN,576,216" or "T,MOVE,600,220" or "T,UP,600,220"
        if (frame.size >= 7 && frame[0] == 'T'.code.toByte() && frame[1] == ','.code.toByte()) {
            val parts = String(frame, StandardCharsets.UTF_8).trim().split(',')
            if (parts.size >= 4) {
                val action = when (parts[1].uppercase()) {
                    "DOWN" -> TouchAction.DOWN
                    "MOVE" -> TouchAction.MOVE
                    "UP" -> TouchAction.UP
                    else -> return null
                }
                val x = parts[2].toFloatOrNull() ?: return null
                val y = parts[3].toFloatOrNull() ?: return null
                return CarPlayTouchEvent(action, x, y, VideoStreamEncoder.VIDEO_WIDTH, VideoStreamEncoder.VIDEO_HEIGHT)
            }
        }

        // Standard CarPlay / USB HID single-touch report: [buttons/tip(1)] [xLo xHi] [yLo yHi] (or prefixed by reportId)
        val offset = if (frame.size >= 6 && (frame[0].toInt() and 0xFF) in 1..4) 1 else 0
        if (frame.size < offset + 5) return null

        val tipPressed = (frame[offset].toInt() and 0x01) != 0
        val bb = ByteBuffer.wrap(frame, offset + 1, 4).order(ByteOrder.LITTLE_ENDIAN)
        val rawX = bb.short.toInt() and 0xFFFF
        val rawY = bb.short.toInt() and 0xFFFF

        // Normalize if head unit reports 0..32767 or 0..4095 HID logical range vs 0..1152 / 0..432 pixels
        val mappedX = when {
            rawX <= VideoStreamEncoder.VIDEO_WIDTH -> rawX.toFloat()
            rawX <= 4095 -> (rawX / 4095f) * VideoStreamEncoder.VIDEO_WIDTH
            else -> (rawX / 32767f) * VideoStreamEncoder.VIDEO_WIDTH
        }
        val mappedY = when {
            rawY <= VideoStreamEncoder.VIDEO_HEIGHT -> rawY.toFloat()
            rawY <= 4095 -> (rawY / 4095f) * VideoStreamEncoder.VIDEO_HEIGHT
            else -> (rawY / 32767f) * VideoStreamEncoder.VIDEO_HEIGHT
        }

        val action = when {
            tipPressed && !wasTouching -> TouchAction.DOWN
            tipPressed && wasTouching -> TouchAction.MOVE
            !tipPressed && wasTouching -> TouchAction.UP
            else -> return null
        }

        return CarPlayTouchEvent(
            action = action,
            x = mappedX,
            y = mappedY,
            sourceWidth = VideoStreamEncoder.VIDEO_WIDTH,
            sourceHeight = VideoStreamEncoder.VIDEO_HEIGHT
        )
    }

    private fun buildTlv8(vararg items: Pair<Int, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((tag, value) in items) {
            var offset = 0
            if (value.isEmpty()) {
                out.write(tag and 0xFF)
                out.write(0)
            } else {
                while (offset < value.size) {
                    val chunkLen = (value.size - offset).coerceAtMost(255)
                    out.write(tag and 0xFF)
                    out.write(chunkLen)
                    out.write(value, offset, chunkLen)
                    offset += chunkLen
                }
            }
        }
        return out.toByteArray()
    }

    private fun logTlv8IfPresent(stage: String, body: ByteArray) {
        if (body.size < 2) return
        val items = mutableListOf<String>()
        var idx = 0
        while (idx + 2 <= body.size) {
            val tag = body[idx].toInt() and 0xFF
            val len = body[idx + 1].toInt() and 0xFF
            if (idx + 2 + len > body.size) break
            items.add("tag=0x%02X(len=%d)".format(tag, len))
            idx += 2 + len
        }
        if (items.isNotEmpty()) {
            BridgeLog.d(LOG_TAG, "$stage TLV8 items: ${items.joinToString()}")
        }
    }

    private fun readU16BE(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
    }

    override fun close() {
        feedbackJob?.cancel()
        hidListenerJob?.cancel()
        runCatching { hidSocket?.close() }
        runCatching { controlIn?.close() }
        runCatching { controlOut?.close() }
        runCatching { controlSocket?.close() }
        hidSocket = null
        controlIn = null
        controlOut = null
        controlSocket = null
        BridgeLog.i(LOG_TAG, "RTSP/CarPlay control session closed")
    }
}

/**
 * Lightweight pure-Kotlin bplist00 reader that extracts dictionary string->integer pairs
 * (such as dataPort, eventPort, hidPort, widthPixels, heightPixels) from airplayd responses.
 */
private object MinimalBinaryPlistParser {
    fun parseIntFields(data: ByteArray): Map<String, Int> {
        if (data.size < 40) return emptyMap()
        val trailer = data.size - 32
        val offsetSize = data[trailer + 6].toInt() and 0xFF
        val objRefSize = data[trailer + 7].toInt() and 0xFF
        val numObjects = readLongBE(data, trailer + 8, 8).toInt()
        val topObject = readLongBE(data, trailer + 16, 8).toInt()
        val offsetTableOffset = readLongBE(data, trailer + 24, 8).toInt()

        if (offsetSize !in 1..8 || objRefSize !in 1..8 || numObjects <= 0 || numObjects > 10_000) {
            return emptyMap()
        }

        val offsets = IntArray(numObjects) { i ->
            readLongBE(data, offsetTableOffset + i * offsetSize, offsetSize).toInt()
        }

        val result = LinkedHashMap<String, Int>()

        fun readObject(objIndex: Int, depth: Int = 0): Any? {
            if (depth > 8 || objIndex !in offsets.indices) return null
            val pos = offsets[objIndex]
            if (pos !in data.indices) return null
            val marker = data[pos].toInt() and 0xFF
            val type = (marker ushr 4) and 0x0F
            val info = marker and 0x0F

            return when (type) {
                0x1 -> { // Integer
                    val byteCount = 1 shl info
                    if (pos + 1 + byteCount > data.size) null
                    else readLongBE(data, pos + 1, byteCount).toInt()
                }
                0x5 -> { // ASCII string
                    val (len, start) = readCount(data, pos, info)
                    if (start + len > data.size) null
                    else String(data, start, len, StandardCharsets.US_ASCII)
                }
                0x6 -> { // UTF-16BE string
                    val (chars, start) = readCount(data, pos, info)
                    val byteLen = chars * 2
                    if (start + byteLen > data.size) null
                    else String(data, start, byteLen, StandardCharsets.UTF_16BE)
                }
                0xA -> { // Array
                    val (count, start) = readCount(data, pos, info)
                    for (i in 0 until count) {
                        val refPos = start + i * objRefSize
                        if (refPos + objRefSize <= data.size) {
                            val ref = readLongBE(data, refPos, objRefSize).toInt()
                            readObject(ref, depth + 1)
                        }
                    }
                    null
                }
                0xD -> { // Dictionary
                    val (count, start) = readCount(data, pos, info)
                    val keysStart = start
                    val valsStart = start + count * objRefSize
                    for (i in 0 until count) {
                        val kPos = keysStart + i * objRefSize
                        val vPos = valsStart + i * objRefSize
                        if (vPos + objRefSize > data.size) break
                        val keyRef = readLongBE(data, kPos, objRefSize).toInt()
                        val valRef = readLongBE(data, vPos, objRefSize).toInt()
                        val keyObj = readObject(keyRef, depth + 1)
                        val valObj = readObject(valRef, depth + 1)
                        if (keyObj is String && valObj is Int) {
                            result[keyObj] = valObj
                        }
                    }
                    null
                }
                else -> null
            }
        }

        readObject(topObject)
        return result
    }

    private fun readCount(data: ByteArray, pos: Int, info: Int): Pair<Int, Int> {
        if (info != 0x0F) return info to (pos + 1)
        if (pos + 1 >= data.size) return 0 to data.size
        val intMarker = data[pos + 1].toInt() and 0xFF
        val byteCount = 1 shl (intMarker and 0x0F)
        val count = readLongBE(data, pos + 2, byteCount).toInt()
        return count to (pos + 2 + byteCount)
    }

    private fun readLongBE(data: ByteArray, offset: Int, length: Int): Long {
        var value = 0L
        for (i in 0 until length) {
            if (offset + i >= data.size) break
            value = (value shl 8) or (data[offset + i].toLong() and 0xFFL)
        }
        return value
    }
}
