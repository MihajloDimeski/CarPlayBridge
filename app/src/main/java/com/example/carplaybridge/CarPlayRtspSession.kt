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
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class CarPlayNegotiatedSession(
    val host: String,
    val controlPort: Int,
    val videoDataPort: Int,
    val audioDataPort: Int? = null,
    val audioControlPort: Int? = null,
    val audioAesKey: ByteArray? = null,
    val audioAesIv: ByteArray? = null,
    val rawAesKey: ByteArray? = null,
    val rawAesIv: ByteArray? = null,
    val eventPort: Int?,
    val hidPort: Int?,
    val width: Int = VideoStreamEncoder.VIDEO_WIDTH,
    val height: Int = VideoStreamEncoder.VIDEO_HEIGHT,
    val streamAesKey: ByteArray? = null,
    val streamAesIv: ByteArray? = null,
    val useZeroTimestamp: Boolean = true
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
        private const val READ_TIMEOUT_MS = 10_000
    }

    private var controlSocket: Socket? = null
    private var controlIn: BufferedInputStream? = null
    private var controlOut: OutputStream? = null
    private var eventSocket: Socket? = null
    private var hidSocket: Socket? = null
    private var timingSocket: DatagramSocket? = null
    private var audioControlSocket: DatagramSocket? = null

    private var feedbackJob: Job? = null
    private var eventChannelJob: Job? = null
    private var timingJob: Job? = null
    private var hidListenerJob: Job? = null

    private var cseq: Int = 1
    private val sessionId: String = UUID.randomUUID().toString().uppercase()
    private val rtspSessionNumber: Long = (SecureRandom().nextLong() and 0x7FFF_FFFFL).coerceAtLeast(1000L)
    private val deviceId: String = "AA:BB:CC:DD:EE:FF"
    private val rtspLock = Any()
    private var protocolVersion: String = "RTSP/1.0"
    private var activeHostIp: String = boundNetwork.gatewayIp
    private var activeControlPort: Int = DEFAULT_AIRPLAY_PORT
    private val hidTouchParser = HidTouchParser()

    // Standard ASN.1 DER prefixes for raw 32-byte X25519 / Ed25519 SubjectPublicKeyInfo
    private val x25519SpkiPrefix = byteArrayOf(
        0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x6E, 0x03, 0x21, 0x00
    )

    /**
     * Discovers airplayd via mDNS (_airplay._tcp) and port probing on 192.168.43.1,
     * then executes RTSP/1.0 AirTunes/320.14 pairing (/auth-setup, /pair-setup, /pair-verify),
     * GET /info, SETUP (session + 1152x432 video stream), and RECORD.
     */
    suspend fun negotiateSession(
        scope: CoroutineScope,
        hostIp: String = boundNetwork.gatewayIp,
        preferredPort: Int? = null,
        useMfiEncryption: Boolean = false,
        useZeroKeyAes: Boolean = true,
        enableAudioStream: Boolean = true
    ): CarPlayNegotiatedSession = withContext(Dispatchers.IO) {
        activeHostIp = hostIp
        val isMockLoopback = (preferredPort != null)
        protocolVersion = if (isMockLoopback) "HTTP/1.1" else "RTSP/1.0"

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
        BridgeLog.i(LOG_TAG, "Connected to airplayd control endpoint at $hostIp:$activePort (proto=$protocolVersion)")

        if (isMockLoopback) {
            // Preserve existing loopback self-test HTTP/1.1 flow
            val infoResp = sendRequest("GET", "/info", null, ByteArray(0))
            BridgeLog.i(LOG_TAG, "GET /info parsed fields: ${extractKeyValuesFromBody(infoResp.body)}")
            sendRequest("POST", "/pair-setup", "application/octet-stream", buildTlv8(0x06 to byteArrayOf(0x01), 0x00 to byteArrayOf(0x00)))
            sendRequest("POST", "/pair-verify", "application/octet-stream", buildTlv8(0x06 to byteArrayOf(0x01), 0x03 to ByteArray(32)))
            val s1 = extractKeyValuesFromBody(sendRequest("POST", "/setup", "application/x-apple-plist+xml", buildSessionSetupPlist().toByteArray(StandardCharsets.UTF_8)).body)
            val s2 = extractKeyValuesFromBody(sendRequest("POST", "/setup", "application/x-apple-plist+xml", buildVideoStreamSetupPlist(VideoStreamEncoder.VIDEO_WIDTH, VideoStreamEncoder.VIDEO_HEIGHT, VideoStreamEncoder.VIDEO_FPS).toByteArray(StandardCharsets.UTF_8)).body)
            val merged = s1 + s2
            val recResp = sendRequest("POST", "/record", null, ByteArray(0))
            BridgeLog.i(LOG_TAG, "POST /record status=${recResp.statusCode} (${recResp.statusLine})")
            val negotiated = CarPlayNegotiatedSession(
                host = hostIp,
                controlPort = activePort,
                videoDataPort = merged["dataPort"] ?: (activePort + 1),
                eventPort = merged["eventPort"],
                hidPort = merged["hidPort"] ?: merged["eventPort"]
            )
            startFeedbackKeepalive(scope)
            negotiated.hidPort?.takeIf { it in 1..65535 }?.let { startHidTouchListener(scope, hostIp, it) }
            return@withContext negotiated
        }

        // --- Real AirTunes/320.14 CarPlay RTSP/1.0 Flow ---
        val localIp = boundNetwork.localIp ?: "192.168.43.2"
        val rtspSessionUri = "rtsp://$localIp/$rtspSessionNumber"
        val cryptoKeys = generateAirPlayCryptoKeys()

        // 1. MFi-SAP Authentication: POST /auth-setup RTSP/1.0 (0x01 + 32B Curve25519 pubkey)
        // AirTunes/320.14 CarPlay head units reply 200 OK with 32B server pubkey + MFi cert + encSig.
        val authSetupBody = ByteArray(33).apply {
            this[0] = 0x01
            System.arraycopy(cryptoKeys.x25519PubRaw, 0, this, 1, 32)
        }
        val authSetupResp = sendRequest("POST", "/auth-setup", "application/octet-stream", authSetupBody)
        var mfiSharedSecret: ByteArray? = null
        var mfiSigAdvanceBytes = 0
        var authSucceeded = false

        if (authSetupResp.statusCode == 200 && authSetupResp.body.size >= 36) {
            authSucceeded = true
            val serverPubRaw = authSetupResp.body.copyOfRange(0, 32)
            val certLen = ByteBuffer.wrap(authSetupResp.body, 32, 4).order(ByteOrder.BIG_ENDIAN).int
            val sigLenOffset = 36 + certLen
            if (certLen in 0..4096 && sigLenOffset + 4 <= authSetupResp.body.size) {
                val sigLen = ByteBuffer.wrap(authSetupResp.body, sigLenOffset, 4).order(ByteOrder.BIG_ENDIAN).int
                if (sigLen in 1..512) {
                    mfiSigAdvanceBytes = sigLen
                }
            }
            mfiSharedSecret = runCatching { computeX25519SharedSecret(cryptoKeys, serverPubRaw) }.getOrNull()
            BridgeLog.i(
                LOG_TAG,
                "POST /auth-setup succeeded (200 OK, body=${authSetupResp.body.size}B, certLen=$certLen, sigLen=$mfiSigAdvanceBytes, sharedSecret=${mfiSharedSecret != null})"
            )
        } else {
            BridgeLog.w(LOG_TAG, "POST /auth-setup returned ${authSetupResp.statusCode}; falling back to /pair-verify")
            val pvM1 = ByteArray(68).apply {
                this[0] = 0x01
                System.arraycopy(cryptoKeys.x25519PubRaw, 0, this, 4, 32)
                System.arraycopy(cryptoKeys.ed25519PubRaw, 0, this, 36, 32)
            }
            val pvM1Resp = sendRequest("POST", "/pair-verify", "application/octet-stream", pvM1)
            if (pvM1Resp.statusCode == 200 && pvM1Resp.body.size >= 96) {
                val pvM3 = runCatching { buildPairVerifyM3(cryptoKeys, pvM1Resp.body) }.getOrNull()
                if (pvM3 != null) {
                    val pvM3Resp = sendRequest("POST", "/pair-verify", "application/octet-stream", pvM3)
                    authSucceeded = (pvM3Resp.statusCode == 200)
                }
            }
        }
        BridgeLog.i(LOG_TAG, "AirTunes auth phase complete (authSucceeded=$authSucceeded)")

        // Bind a local UDP socket on boundNetwork for CarPlay NTP timingPort
        val localTimingPort = openLocalTimingSocket()

        // 2. RTSP SETUP Phase 1 (Session Setup) using application/x-apple-binary-plist (bplist00)
        val rng = SecureRandom()
        val rawAesKey = ByteArray(16).also { rng.nextBytes(it) }
        val rawAesIv = ByteArray(16).also { rng.nextBytes(it) }

        val setup1None = linkedMapOf<String, Any>(
            "deviceID" to deviceId,
            "macAddress" to deviceId,
            "model" to "iPhone14,2",
            "name" to "CarPlayBridge",
            "osBuildVersion" to "20A362",
            "sessionUUID" to sessionId,
            "sourceVersion" to "320.20",
            "timingProtocol" to "None"
        )
        val setup1Ntp = linkedMapOf<String, Any>(
            "deviceID" to deviceId,
            "macAddress" to deviceId,
            "model" to "iPhone14,2",
            "name" to "CarPlayBridge",
            "osBuildVersion" to "20A362",
            "sessionUUID" to sessionId,
            "sourceVersion" to "320.20",
            "timingProtocol" to "NTP",
            "timingPort" to localTimingPort
        )

        var activeAesKeyForStream: ByteArray? = null
        val usingTimingNone = false

        fun maybeAttachMfi(base: LinkedHashMap<String, Any>): LinkedHashMap<String, Any> {
            val copy = LinkedHashMap(base)
            if (useMfiEncryption && mfiSharedSecret != null) {
                val encKey = encryptWithMfiSap(mfiSharedSecret, rawAesKey, mfiSigAdvanceBytes)
                copy["et"] = 16
                copy["eiv"] = rawAesIv
                copy["ekey"] = encKey
                activeAesKeyForStream = rawAesKey
            } else if (useZeroKeyAes) {
                // AirPlay CarPlay unpaired et=1 (NONE) still encrypts VideoFrame (opcode=0)
                // with AES-128-CTR derived from a 16-byte all-zero session key.
                copy["et"] = 1
                activeAesKeyForStream = ByteArray(16)
            }
            return copy
        }

        // AirTunes/320.14 requires timingProtocol="NTP" + local timingPort (omitting timingPort stalls SETUP #2)
        var setupSessionResp = sendRequest(
            method = "SETUP",
            path = rtspSessionUri,
            contentType = "application/x-apple-binary-plist",
            body = MinimalBinaryPlistWriter.encode(maybeAttachMfi(setup1Ntp))
        )
        if (setupSessionResp.statusCode != 200 && (useMfiEncryption || useZeroKeyAes)) {
            BridgeLog.w(LOG_TAG, "SETUP #1 with et=${if (useMfiEncryption) 16 else 1} returned ${setupSessionResp.statusCode}; falling back to SETUP #1 without et (keeping zero-key AES=$useZeroKeyAes)")
            activeAesKeyForStream = if (useZeroKeyAes) ByteArray(16) else null
            setupSessionResp = sendRequest(
                method = "SETUP",
                path = rtspSessionUri,
                contentType = "application/x-apple-binary-plist",
                body = MinimalBinaryPlistWriter.encode(setup1Ntp)
            )
        }
        if (setupSessionResp.body.isNotEmpty()) {
            BridgeLog.i(LOG_TAG, "SETUP #1 decoded bplist: ${MinimalBinaryPlistParser.parseDebugTree(setupSessionResp.body)}")
        }
        val sessionFields = extractKeyValuesFromBody(setupSessionResp.body)
        BridgeLog.i(
            LOG_TAG,
            "SETUP (session) status=${setupSessionResp.statusCode} timingNone=$usingTimingNone mfiEnc=${activeAesKeyForStream != null} parsed fields: $sessionFields"
        )

        // 2b. Immediately connect the CarPlay TCP event channel + NTP timing sync returned by SETUP #1!
        // AirPlayReceiverSession requires eventPort connected before / during stream SETUP #2.
        val negotiatedEventPort = sessionFields["eventPort"]
        val serverTimingPort = sessionFields["timingPort"]
        if (negotiatedEventPort != null && negotiatedEventPort in 1..65535) {
            connectAndStartEventChannel(scope, hostIp, negotiatedEventPort)
        }
        if (serverTimingPort != null && serverTimingPort in 1..65535) {
            startNtpTimingSync(scope, hostIp, serverTimingPort)
        }

        // 3. Query GET /info now that SETUP #1 established the CarPlay session
        val infoQueryBplist = MinimalBinaryPlistWriter.encode(
            linkedMapOf("qualifier" to listOf("txtAirPlay"))
        )
        val infoResp = sendRequest(
            method = "GET",
            path = "/info",
            contentType = "application/x-apple-binary-plist",
            body = infoQueryBplist
        )
        if (infoResp.body.isNotEmpty()) {
            BridgeLog.i(LOG_TAG, "GET /info decoded bplist: ${MinimalBinaryPlistParser.parseDebugTree(infoResp.body)}")
            MinimalBinaryPlistParser.parseKeySubtree(infoResp.body, "displays")?.let { disp ->
                BridgeLog.i(LOG_TAG, "GET /info displays: $disp")
            }
            MinimalBinaryPlistParser.parseKeySubtree(infoResp.body, "audioFormats")?.let { af ->
                BridgeLog.i(LOG_TAG, "GET /info audioFormats: $af")
            }
            (MinimalBinaryPlistParser.parseObject(infoResp.body) as? Map<*, *>)?.get("audioFormats")?.let { fullAf ->
                BridgeLog.i(LOG_TAG, "GET /info audioFormats FULL: $fullAf")
            }
            MinimalBinaryPlistParser.parseKeySubtree(infoResp.body, "hidDevices")?.let { hid ->
                BridgeLog.i(LOG_TAG, "GET /info hidDevices: $hid")
            }
            loadTouchHidDescriptorFromInfo(infoResp.body)
        }
        val infoSummary = extractKeyValuesFromBody(infoResp.body)
        BridgeLog.i(LOG_TAG, "GET /info status=${infoResp.statusCode} parsed int fields: $infoSummary")

        // 4. Optional RTSP SETUP Phase 3 (Main Audio Stream, type=100) BEFORE RECORD
        var negotiatedAudioDataPort: Int? = null
        var negotiatedAudioControlPort: Int? = null
        var negotiatedAudioConnId: Long = rtspSessionNumber + 1L
        if (enableAudioStream) runCatching {
            val localAudioCtrlPort = openLocalAudioControlSocket()
            val preferredFormat = CarPlayAudioStreamer.AUDIO_FORMAT_AAC_LC_48K_STEREO
            val streamWithId = linkedMapOf<String, Any>(
                "type" to 100,
                "streamConnectionID" to negotiatedAudioConnId,
                "audioType" to "media",
                "audioFormat" to preferredFormat,
                "ct" to 4, // AAC-LC
                "sr" to CarPlayAudioStreamer.SAMPLE_RATE,
                "ch" to CarPlayAudioStreamer.CHANNELS,
                "ss" to 16,
                "spf" to CarPlayAudioStreamer.AAC_SAMPLES_PER_FRAME,
                "controlPort" to localAudioCtrlPort
            )
            var audioResp = sendRequest(
                method = "SETUP",
                path = rtspSessionUri,
                contentType = "application/x-apple-binary-plist",
                body = MinimalBinaryPlistWriter.encode(linkedMapOf("streams" to listOf(streamWithId)))
            )
            if (audioResp.statusCode != 200) {
                val streamMin = linkedMapOf<String, Any>(
                    "type" to 100,
                    "audioType" to "media",
                    "audioFormat" to preferredFormat,
                    "ct" to 4,
                    "spf" to CarPlayAudioStreamer.AAC_SAMPLES_PER_FRAME,
                    "controlPort" to localAudioCtrlPort
                )
                audioResp = sendRequest(
                    method = "SETUP",
                    path = rtspSessionUri,
                    contentType = "application/x-apple-binary-plist",
                    body = MinimalBinaryPlistWriter.encode(linkedMapOf("streams" to listOf(streamMin)))
                )
            }
            val decoded = if (audioResp.body.isNotEmpty()) MinimalBinaryPlistParser.parseDebugTree(audioResp.body) else ""
            val audioFields = extractKeyValuesFromBody(audioResp.body)
            BridgeLog.i(LOG_TAG, "SETUP #3 audio (pre-RECORD) status=${audioResp.statusCode} fields=$audioFields $decoded")
            if (audioResp.statusCode == 200 && audioFields["dataPort"] != null) {
                negotiatedAudioDataPort = audioFields["dataPort"]
                negotiatedAudioControlPort = audioFields["controlPort"]
                val respRoot = MinimalBinaryPlistParser.parseObject(audioResp.body) as? Map<*, *>
                val respStreams = respRoot?.get("streams") as? List<*>
                val respId = (respStreams?.firstOrNull() as? Map<*, *>)?.get("streamConnectionID") as? Long
                if (respId != null) negotiatedAudioConnId = respId
            }
        }.onFailure {
            BridgeLog.w(LOG_TAG, "SETUP #3 (audio stream) warning: ${it.message}")
        }

        // 5. RTSP RECORD + FLUSH (if audio enabled) + modesChanged BEFORE SETUP #2
        val recordHeaders = if (negotiatedAudioDataPort != null) {
            mapOf("RTP-Info" to "seq=1;rtptime=0")
        } else {
            emptyMap()
        }
        val recordResp = sendRequest(
            method = "RECORD",
            path = rtspSessionUri,
            contentType = null,
            body = ByteArray(0),
            extraHeaders = recordHeaders
        )
        BridgeLog.i(LOG_TAG, "RECORD status=${recordResp.statusCode} (${recordResp.statusLine})")
        if (negotiatedAudioDataPort != null) {
            runCatching {
                val flushResp = sendRequest(
                    method = "FLUSH",
                    path = rtspSessionUri,
                    contentType = null,
                    body = ByteArray(0),
                    extraHeaders = mapOf("RTP-Info" to "seq=1;rtptime=0")
                )
                BridgeLog.i(LOG_TAG, "FLUSH (audio RTP-Info) status=${flushResp.statusCode} (${flushResp.statusLine})")
            }.onFailure {
                BridgeLog.w(LOG_TAG, "FLUSH warning: ${it.message}")
            }
        }

        // 5. CarPlay mode arbitration: send modesChanged (Controller owns Main Screen resourceID=1)
        runCatching {
            val modesChangedBplist = MinimalBinaryPlistWriter.encode(
                linkedMapOf(
                    "type" to "modesChanged",
                    "params" to linkedMapOf(
                        "appStates" to listOf(
                            linkedMapOf("appStateID" to 1, "entity" to 0, "speechMode" to -1),
                            linkedMapOf("appStateID" to 2, "entity" to 0),
                            linkedMapOf("appStateID" to 3, "entity" to 0)
                        ),
                        "resources" to listOf(
                            linkedMapOf("resourceID" to 1, "entity" to 1),
                            linkedMapOf("resourceID" to 2, "entity" to if (enableAudioStream) 1 else 2)
                        )
                    )
                )
            )
            val modeResp = sendRequest(
                method = "POST",
                path = "/command",
                contentType = "application/x-apple-binary-plist",
                body = modesChangedBplist
            )
            BridgeLog.i(
                LOG_TAG,
                "POST /command (modesChanged screen=controller) status=${modeResp.statusCode} " +
                    if (modeResp.body.isNotEmpty()) MinimalBinaryPlistParser.parseDebugTree(modeResp.body) else ""
            )
        }.onFailure {
            BridgeLog.w(LOG_TAG, "POST /command (modesChanged) warning: ${it.message}")
        }

        // 6. RTSP SETUP Phase 2 (Main Screen Video Stream, type=110) with displayUUID + 1152x432
        val displayUuid = MinimalBinaryPlistParser.parseFirstDisplayUuid(infoResp.body)
        BridgeLog.i(LOG_TAG, "Parsed 7090P primary displayUUID=$displayUuid")
        val videoStreamMap = linkedMapOf<String, Any>(
            "type" to 110,
            "streamConnectionID" to rtspSessionNumber,
            "latencyMs" to 40,
            "widthPixels" to VideoStreamEncoder.VIDEO_WIDTH,
            "heightPixels" to VideoStreamEncoder.VIDEO_HEIGHT
        ).apply {
            if (!displayUuid.isNullOrBlank()) {
                put("displayUUID", displayUuid)
            }
        }
        var setupStreamResp = sendRequest(
            method = "SETUP",
            path = rtspSessionUri,
            contentType = "application/x-apple-binary-plist",
            body = MinimalBinaryPlistWriter.encode(linkedMapOf("streams" to listOf(videoStreamMap)))
        )
        if (setupStreamResp.statusCode != 200) {
            val setup2Minimal = MinimalBinaryPlistWriter.encode(
                linkedMapOf(
                    "streams" to listOf(
                        linkedMapOf(
                            "type" to 110,
                            "streamConnectionID" to rtspSessionNumber,
                            "latencyMs" to 40
                        )
                    )
                )
            )
            setupStreamResp = sendRequest(
                method = "SETUP",
                path = rtspSessionUri,
                contentType = "application/x-apple-binary-plist",
                body = setup2Minimal
            )
        }
        if (setupStreamResp.body.isNotEmpty()) {
            BridgeLog.i(LOG_TAG, "SETUP #2 decoded bplist: ${MinimalBinaryPlistParser.parseDebugTree(setupStreamResp.body)}")
        }
        val streamFields = extractKeyValuesFromBody(setupStreamResp.body)
        BridgeLog.i(LOG_TAG, "SETUP (video stream) status=${setupStreamResp.statusCode} parsed fields: $streamFields")

        val mergedFields = sessionFields + streamFields
        val negotiatedVideoPort = mergedFields["dataPort"]
            ?: mergedFields["videoPort"]
            ?: mergedFields["streamPort"]
            ?: throw IOException(
                "airplayd did not return a video dataPort (GET /info=${infoResp.statusCode}, " +
                    "SETUP1=${setupSessionResp.statusCode}, SETUP2=${setupStreamResp.statusCode})"
            )
        val negotiatedHidPort = mergedFields["hidPort"] ?: mergedFields["controlPort"]

        // Derive AirPlay video & audio stream AES-128-CTR key/IV (either MFi rawAesKey or 16-byte all-zero key for et=1/unpaired)
        val streamCrypto: Pair<ByteArray, ByteArray>? = activeAesKeyForStream?.let { key16 ->
            deriveAirPlayStreamKeyIv(key16, java.lang.Long.toUnsignedString(rtspSessionNumber))
        }
        val audioCrypto: Pair<ByteArray, ByteArray>? = if (negotiatedAudioDataPort != null && activeAesKeyForStream != null) {
            deriveAirPlayStreamKeyIv(activeAesKeyForStream!!, java.lang.Long.toUnsignedString(negotiatedAudioConnId))
        } else {
            null
        }

        val negotiated = CarPlayNegotiatedSession(
            host = hostIp,
            controlPort = activePort,
            videoDataPort = negotiatedVideoPort,
            audioDataPort = negotiatedAudioDataPort,
            audioControlPort = negotiatedAudioControlPort,
            audioAesKey = audioCrypto?.first,
            audioAesIv = audioCrypto?.second,
            rawAesKey = activeAesKeyForStream,
            rawAesIv = if (activeAesKeyForStream != null && useMfiEncryption) rawAesIv else ByteArray(16),
            eventPort = negotiatedEventPort,
            hidPort = negotiatedHidPort,
            width = VideoStreamEncoder.VIDEO_WIDTH,
            height = VideoStreamEncoder.VIDEO_HEIGHT,
            streamAesKey = streamCrypto?.first,
            streamAesIv = streamCrypto?.second,
            useZeroTimestamp = usingTimingNone
        )

        startFeedbackKeepalive(scope)
        if (negotiatedHidPort != null && negotiatedHidPort in 1..65535 && negotiatedHidPort != negotiatedEventPort) {
            startHidTouchListener(scope, hostIp, negotiatedHidPort)
        }

        negotiated
    }

    private data class AirPlayCryptoKeys(
        val x25519KeyPair: KeyPair?,
        val x25519PubRaw: ByteArray,
        val ed25519KeyPair: KeyPair?,
        val ed25519PubRaw: ByteArray
    )

    private fun generateAirPlayCryptoKeys(): AirPlayCryptoKeys {
        val xKp = runCatching { KeyPairGenerator.getInstance("X25519").generateKeyPair() }.getOrNull()
        val edKp = runCatching { KeyPairGenerator.getInstance("Ed25519").generateKeyPair() }.getOrNull()
        val rng = SecureRandom()
        val xRaw = xKp?.public?.encoded?.let { if (it.size >= 32) it.copyOfRange(it.size - 32, it.size) else null }
            ?: ByteArray(32).also { rng.nextBytes(it) }
        val edRaw = edKp?.public?.encoded?.let { if (it.size >= 32) it.copyOfRange(it.size - 32, it.size) else null }
            ?: ByteArray(32).also { rng.nextBytes(it) }
        BridgeLog.d(LOG_TAG, "Generated AirPlay keys: x25519=${xKp != null} ed25519=${edKp != null}")
        return AirPlayCryptoKeys(xKp, xRaw, edKp, edRaw)
    }

    private fun computeX25519SharedSecret(keys: AirPlayCryptoKeys, serverXPubRaw: ByteArray): ByteArray {
        val xKp = keys.x25519KeyPair ?: throw IOException("X25519 keypair unavailable")
        val serverSpki = x25519SpkiPrefix + serverXPubRaw
        val serverPubKey = KeyFactory.getInstance("X25519").generatePublic(X509EncodedKeySpec(serverSpki))
        val ka = KeyAgreement.getInstance("X25519")
        ka.init(xKp.private)
        ka.doPhase(serverPubKey, true)
        return ka.generateSecret()
    }

    private fun encryptWithMfiSap(sharedSecret: ByteArray, plaintext: ByteArray, advanceBytes: Int): ByteArray {
        val sha512 = MessageDigest.getInstance("SHA-512")
        sha512.update("AES-Key".toByteArray(StandardCharsets.US_ASCII))
        sha512.update(sharedSecret)
        val aesKey = sha512.digest().copyOfRange(0, 16)

        sha512.reset()
        sha512.update("AES-IV".toByteArray(StandardCharsets.US_ASCII))
        sha512.update(sharedSecret)
        val aesIv = sha512.digest().copyOfRange(0, 16)

        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(aesIv))
        if (advanceBytes > 0) {
            cipher.update(ByteArray(advanceBytes))
        }
        return cipher.doFinal(plaintext)
    }

    private fun deriveAirPlayStreamKeyIv(rawAesKey: ByteArray, streamConnectionId: String): Pair<ByteArray, ByteArray> {
        val sha512 = MessageDigest.getInstance("SHA-512")
        sha512.update("AirPlayStreamKey$streamConnectionId".toByteArray(StandardCharsets.US_ASCII))
        sha512.update(rawAesKey)
        val streamKey = sha512.digest().copyOfRange(0, 16)

        sha512.reset()
        sha512.update("AirPlayStreamIV$streamConnectionId".toByteArray(StandardCharsets.US_ASCII))
        sha512.update(rawAesKey)
        val streamIv = sha512.digest().copyOfRange(0, 16)

        BridgeLog.i(LOG_TAG, "Derived AirPlayStreamKey/IV for streamConnectionID=$streamConnectionId")
        return streamKey to streamIv
    }

    private fun loadTouchHidDescriptorFromInfo(infoBody: ByteArray) {
        val root = MinimalBinaryPlistParser.parseObject(infoBody) as? Map<*, *> ?: return
        val hidDevices = root["hidDevices"] as? List<*> ?: return
        for (item in hidDevices) {
            val dev = item as? Map<*, *> ?: continue
            val name = dev["name"]?.toString().orEmpty()
            val uuid = dev["uuid"]?.toString().orEmpty()
            val desc = dev["hidDescriptor"] as? ByteArray ?: continue
            if (name.contains("Touch", ignoreCase = true) || uuid == "0") {
                hidTouchParser.loadDescriptor(uuid.ifBlank { "0" }, desc)
                return
            }
        }
    }

    private fun handleEventCommand(statusLine: String, headers: Map<String, String>, body: ByteArray) {
        val parsed = MinimalBinaryPlistParser.parseObject(body) as? Map<*, *>
        if (parsed != null && parsed["type"]?.toString() == "hidSendReport") {
            val uuid = parsed["uuid"]?.toString().orEmpty()
            val report = parsed["hidReport"] as? ByteArray
            if (report != null) {
                if (uuid == hidTouchParser.touchDeviceUuid) {
                    val touchEvent = hidTouchParser.parseTouchReport(report)
                    if (touchEvent != null) {
                        onTouchEvent(touchEvent)
                    }
                    return
                } else {
                    BridgeLog.i(LOG_TAG, "EVENT HID BTN uuid=$uuid (${report.size}B) HEX=${report.toHexString()}")
                    return
                }
            }
        }
        val decoded = MinimalBinaryPlistParser.parseDebugTree(body)
        BridgeLog.i(LOG_TAG, "EVENT RX: $statusLine | headers=$headers | body=${body.size}B $decoded")
    }

    private fun openLocalAudioControlSocket(): Int {
        return runCatching {
            val sock = DatagramSocket()
            boundNetwork.network?.bindSocket(sock)
            audioControlSocket = sock
            BridgeLog.d(LOG_TAG, "Bound local CarPlay audio control UDP socket on port ${sock.localPort}")
            sock.localPort
        }.getOrElse { 50020 }
    }

    private fun findMediaAudioOutputMask(infoBody: ByteArray): Long {
        val root = MinimalBinaryPlistParser.parseObject(infoBody) as? Map<*, *> ?: return 0L
        val formats = root["audioFormats"] as? List<*> ?: return 0L
        for (item in formats) {
            val m = item as? Map<*, *> ?: continue
            val t = (m["type"] as? Number)?.toInt()
            val at = m["audioType"]?.toString()
            val outMask = (m["audioOutputFormats"] as? Number)?.toLong() ?: 0L
            if (t == 100 && at == "media" && outMask != 0L) return outMask
        }
        for (item in formats) {
            val m = item as? Map<*, *> ?: continue
            val outMask = (m["audioOutputFormats"] as? Number)?.toLong() ?: 0L
            if (outMask != 0L) return outMask
        }
        return 0L
    }

    private fun openLocalTimingSocket(): Int {
        return runCatching {
            val sock = DatagramSocket()
            boundNetwork.network?.bindSocket(sock)
            timingSocket = sock
            BridgeLog.d(LOG_TAG, "Bound local NTP timing UDP socket on port ${sock.localPort}")
            sock.localPort
        }.getOrElse { 50010 }
    }

    /**
     * Connects to the CarPlay TCP event channel returned by SETUP #1 and handles reverse-RTSP/HTTP
     * messages from the head unit (e.g. POST /command, POST /event, HID reports) with 200 OK replies.
     */
    private fun connectAndStartEventChannel(scope: CoroutineScope, hostIp: String, eventPort: Int) {
        eventChannelJob?.cancel()
        runCatching { eventSocket?.close() }
        try {
            val sock = boundNetwork.socketFactory.createSocket()
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(hostIp, eventPort), CONNECT_TIMEOUT_MS)
            eventSocket = sock
            BridgeLog.i(LOG_TAG, "Connected CarPlay TCP event channel at $hostIp:$eventPort")

            eventChannelJob = scope.launch(Dispatchers.IO) {
                try {
                    val ins = BufferedInputStream(sock.getInputStream())
                    val out = sock.getOutputStream()
                    while (isActive) {
                        val req = readHttpRtspResponse(ins)
                        val cseqVal = req.headers["cseq"] ?: "0"
                        // Reply 200 OK immediately so airplayd never stalls waiting on event ack
                        val reply = "RTSP/1.0 200 OK\r\nCSeq: $cseqVal\r\nContent-Length: 0\r\n\r\n"
                            .toByteArray(StandardCharsets.US_ASCII)
                        out.write(reply)
                        out.flush()

                        if (req.body.isNotEmpty()) {
                            handleEventCommand(req.statusLine, req.headers, req.body)
                        } else {
                            BridgeLog.d(LOG_TAG, "EVENT RX: ${req.statusLine} | headers=${req.headers} | body=0B")
                        }
                    }
                } catch (e: Exception) {
                    BridgeLog.w(LOG_TAG, "CarPlay event channel closed: ${e.message}")
                }
            }
        } catch (e: Exception) {
            BridgeLog.w(LOG_TAG, "Failed to connect CarPlay event channel $hostIp:$eventPort: ${e.message}")
        }
    }

    /**
     * Runs an AirPlay NTP timing responder (RFC 3550 / AirPlay 32-byte timing packets) on timingSocket
     * and sends an initial NTP query to the head unit's timingPort.
     */
    private fun startNtpTimingSync(scope: CoroutineScope, hostIp: String, serverTimingPort: Int) {
        val sock = timingSocket ?: return
        timingJob?.cancel()
        timingJob = scope.launch(Dispatchers.IO) {
            try {
                val peerAddr = InetAddress.getByName(hostIp)
                // Send one initial 32-byte AirPlay NTP Timing Request (0x80 0xD2 0x00 0x07 ...)
                val req = ByteArray(32)
                req[0] = 0x80.toByte()
                req[1] = 0xD2.toByte() // PT=82 (Timing Request) with marker bit
                req[2] = 0x00
                req[3] = 0x07
                writeNtpNow(req, 24)
                sock.send(DatagramPacket(req, req.size, peerAddr, serverTimingPort))
                BridgeLog.d(LOG_TAG, "Sent initial AirPlay NTP timing request to $hostIp:$serverTimingPort")

                val rxBuf = ByteArray(128)
                val rxPkt = DatagramPacket(rxBuf, rxBuf.size)
            var loggedFirstNtp = false
            while (isActive) {
                sock.receive(rxPkt)
                val pt = rxBuf[1].toInt() and 0x7F
                if (!loggedFirstNtp) {
                    loggedFirstNtp = true
                    BridgeLog.i(LOG_TAG, "NTP RX #1 from ${rxPkt.address.hostAddress}:${rxPkt.port} (${rxPkt.length}B pt=$pt) HEX=${rxBuf.toHexString(0, rxPkt.length.coerceAtMost(32))}")
                } else {
                    BridgeLog.d(LOG_TAG, "NTP RX from ${rxPkt.address.hostAddress}:${rxPkt.port} (${rxPkt.length}B pt=$pt)")
                }
                if (rxPkt.length >= 32 && pt == 82) {
                        // Incoming Timing Request -> send Timing Response (0x80 0xD3)
                        val resp = ByteArray(32)
                        resp[0] = 0x80.toByte()
                        resp[1] = 0xD3.toByte()
                        resp[2] = rxBuf[2]
                        resp[3] = rxBuf[3]
                        // Reference timestamp = peer's transmit timestamp (bytes 24..31 -> 8..15)
                        System.arraycopy(rxBuf, 24, resp, 8, 8)
                        writeNtpNow(resp, 16) // Receive time
                        writeNtpNow(resp, 24) // Transmit time
                        sock.send(DatagramPacket(resp, resp.size, rxPkt.address, rxPkt.port))
                    }
                }
            } catch (e: Exception) {
                BridgeLog.d(LOG_TAG, "NTP timing loop ended: ${e.message}")
            }
        }
    }

    private fun writeNtpNow(buf: ByteArray, offset: Int) {
        val nowMs = System.currentTimeMillis()
        val ntpSec = (nowMs / 1000L) + 2208988800L
        val ntpFrac = ((nowMs % 1000L) * 0x1_0000_0000L) / 1000L
        val bb = ByteBuffer.wrap(buf, offset, 8).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(ntpSec.toInt())
        bb.putInt(ntpFrac.toInt())
    }

    private fun buildPairVerifyM3(keys: AirPlayCryptoKeys, m2Body: ByteArray): ByteArray? {
        val xKp = keys.x25519KeyPair ?: return null
        val edKp = keys.ed25519KeyPair ?: return null
        val serverXPubRaw = m2Body.copyOfRange(0, 32)
        val serverSpki = x25519SpkiPrefix + serverXPubRaw
        val serverPubKey = KeyFactory.getInstance("X25519").generatePublic(X509EncodedKeySpec(serverSpki))

        val ka = KeyAgreement.getInstance("X25519")
        ka.init(xKp.private)
        ka.doPhase(serverPubKey, true)
        val sharedSecret = ka.generateSecret()

        val sha512 = MessageDigest.getInstance("SHA-512")
        sha512.update("Pair-Verify-AES-Key".toByteArray(StandardCharsets.US_ASCII))
        sha512.update(sharedSecret)
        val aesKey = sha512.digest().copyOfRange(0, 16)

        sha512.reset()
        sha512.update("Pair-Verify-AES-IV".toByteArray(StandardCharsets.US_ASCII))
        sha512.update(sharedSecret)
        val aesIv = sha512.digest().copyOfRange(0, 16)

        val sig = Signature.getInstance("Ed25519")
        sig.initSign(edKp.private)
        sig.update(keys.x25519PubRaw)
        sig.update(serverXPubRaw)
        val rawSignature = sig.sign() // 64 bytes

        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(aesIv))
        // Advance CTR keystream by 64 bytes (matching server M2 encrypted signature block)
        cipher.update(ByteArray(64))
        val encryptedSig = cipher.doFinal(rawSignature)

        return ByteArray(68).apply {
            // [00 00 00 00][64B encrypted signature]
            System.arraycopy(encryptedSig, 0, this, 4, encryptedSig.size.coerceAtMost(64))
        }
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
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap()
    ): HttpRtspResponse = synchronized(rtspLock) {
        val out = controlOut ?: throw IOException("RTSP control OutputStream not open")
        val ins = controlIn ?: throw IOException("RTSP control InputStream not open")

        val currentSeq = cseq++
        val requestTarget = path
        val headerBuilder = StringBuilder()
        headerBuilder.append("$method $requestTarget $protocolVersion\r\n")
        headerBuilder.append("CSeq: $currentSeq\r\n")
        headerBuilder.append("User-Agent: AirPlay/320.20\r\n")
        headerBuilder.append("X-Apple-Device-ID: $deviceId\r\n")
        headerBuilder.append("X-Apple-Session-ID: $sessionId\r\n")
        if (contentType != null) {
            headerBuilder.append("Content-Type: $contentType\r\n")
        }
        for ((hk, hv) in extraHeaders) {
            headerBuilder.append("$hk: $hv\r\n")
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
            BridgeLog.i(LOG_TAG, "Starting periodic POST /feedback keepalive loop (every 1000ms, bplist00 body)")
            val emptyBplist = MinimalBinaryPlistWriter.encode(linkedMapOf<String, Any>())
            while (isActive) {
                delay(1_000L)
                try {
                    val fbResp = sendRequest(
                        method = "POST",
                        path = "/feedback",
                        contentType = "application/x-apple-binary-plist",
                        body = emptyBplist
                    )
                    if (fbResp.body.isNotEmpty()) {
                        BridgeLog.d(LOG_TAG, "POST /feedback body: ${MinimalBinaryPlistParser.parseDebugTree(fbResp.body)}")
                    }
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
        eventChannelJob?.cancel()
        timingJob?.cancel()
        hidListenerJob?.cancel()
        // Best-effort RTSP TEARDOWN so 7090P airplayd exits CarPlay cleanly
        runCatching {
            val out = controlOut
            if (out != null && protocolVersion == "RTSP/1.0") {
                val localIp = boundNetwork.localIp ?: "192.168.43.2"
                val td = "TEARDOWN rtsp://$localIp/$rtspSessionNumber RTSP/1.0\r\nCSeq: ${cseq++}\r\nUser-Agent: AirPlay/320.20\r\nX-Apple-Device-ID: $deviceId\r\nX-Apple-Session-ID: $sessionId\r\nContent-Length: 0\r\n\r\n"
                out.write(td.toByteArray(StandardCharsets.US_ASCII))
                out.flush()
            }
        }
        runCatching { eventSocket?.close() }
        runCatching { hidSocket?.close() }
        runCatching { timingSocket?.close() }
        runCatching { audioControlSocket?.close() }
        runCatching { controlIn?.close() }
        runCatching { controlOut?.close() }
        runCatching { controlSocket?.close() }
        eventSocket = null
        hidSocket = null
        timingSocket = null
        audioControlSocket = null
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
    fun parseObject(data: ByteArray): Any? {
        if (data.size < 40 ||
            data[0] != 'b'.code.toByte() ||
            data[1] != 'p'.code.toByte() ||
            data[2] != 'l'.code.toByte() ||
            data[3] != 'i'.code.toByte()
        ) {
            return null
        }
        return runCatching {
            val trailer = data.size - 32
            val offsetSize = data[trailer + 6].toInt() and 0xFF
            val objRefSize = data[trailer + 7].toInt() and 0xFF
            val numObjects = readLongBE(data, trailer + 8, 8).toInt()
            val topObject = readLongBE(data, trailer + 16, 8).toInt()
            val offsetTableOffset = readLongBE(data, trailer + 24, 8).toInt()
            if (offsetSize !in 1..8 || objRefSize !in 1..8 || numObjects <= 0 || numObjects > 10_000) {
                return@runCatching null
            }
            val offsets = IntArray(numObjects) { i ->
                readLongBE(data, offsetTableOffset + i * offsetSize, offsetSize).toInt()
            }
            fun decode(idx: Int, depth: Int = 0): Any? {
                if (depth > 10 || idx !in offsets.indices) return null
                val pos = offsets[idx]
                if (pos !in data.indices) return null
                val marker = data[pos].toInt() and 0xFF
                val type = (marker ushr 4) and 0x0F
                val info = marker and 0x0F
                return when (type) {
                    0x0 -> when (info) {
                        0x8 -> false
                        0x9 -> true
                        else -> null
                    }
                    0x1 -> {
                        val byteCount = 1 shl info
                        if (pos + 1 + byteCount > data.size) null else readLongBE(data, pos + 1, byteCount)
                    }
                    0x4 -> {
                        val (len, start) = readCount(data, pos, info)
                        val end = (start + len).coerceAtMost(data.size)
                        if (start <= end) data.copyOfRange(start, end) else ByteArray(0)
                    }
                    0x5 -> {
                        val (len, start) = readCount(data, pos, info)
                        String(data, start, len.coerceAtMost((data.size - start).coerceAtLeast(0)), StandardCharsets.US_ASCII)
                    }
                    0x6 -> {
                        val (chars, start) = readCount(data, pos, info)
                        val byteLen = (chars * 2).coerceAtMost((data.size - start).coerceAtLeast(0))
                        String(data, start, byteLen, StandardCharsets.UTF_16BE)
                    }
                    0xA -> {
                        val (count, start) = readCount(data, pos, info)
                        val list = ArrayList<Any?>(count.coerceAtMost(256))
                        for (i in 0 until count.coerceAtMost(256)) {
                            val refPos = start + i * objRefSize
                            if (refPos + objRefSize > data.size) break
                            val ref = readLongBE(data, refPos, objRefSize).toInt()
                            list.add(decode(ref, depth + 1))
                        }
                        list
                    }
                    0xD -> {
                        val (count, start) = readCount(data, pos, info)
                        val valsStart = start + count * objRefSize
                        val map = LinkedHashMap<String, Any?>(count.coerceAtMost(256))
                        for (i in 0 until count.coerceAtMost(256)) {
                            val kPos = start + i * objRefSize
                            val vPos = valsStart + i * objRefSize
                            if (vPos + objRefSize > data.size) break
                            val kRef = readLongBE(data, kPos, objRefSize).toInt()
                            val vRef = readLongBE(data, vPos, objRefSize).toInt()
                            val kObj = decode(kRef, depth + 1)
                            if (kObj != null) {
                                map[kObj.toString()] = decode(vRef, depth + 1)
                            }
                        }
                        map
                    }
                    else -> null
                }
            }
            decode(topObject)
        }.getOrNull()
    }

    fun parseDebugTree(data: ByteArray): String {
        if (data.size < 40 ||
            data[0] != 'b'.code.toByte() ||
            data[1] != 'p'.code.toByte() ||
            data[2] != 'l'.code.toByte() ||
            data[3] != 'i'.code.toByte()
        ) {
            return String(data, StandardCharsets.UTF_8).take(400)
        }
        return runCatching {
            val trailer = data.size - 32
            val offsetSize = data[trailer + 6].toInt() and 0xFF
            val objRefSize = data[trailer + 7].toInt() and 0xFF
            val numObjects = readLongBE(data, trailer + 8, 8).toInt()
            val topObject = readLongBE(data, trailer + 16, 8).toInt()
            val offsetTableOffset = readLongBE(data, trailer + 24, 8).toInt()
            if (offsetSize !in 1..8 || objRefSize !in 1..8 || numObjects <= 0 || numObjects > 10_000) {
                return@runCatching "<invalid bplist trailer>"
            }
            val offsets = IntArray(numObjects) { i ->
                readLongBE(data, offsetTableOffset + i * offsetSize, offsetSize).toInt()
            }
            fun formatObj(idx: Int, depth: Int = 0): String {
                if (depth > 8 || idx !in offsets.indices) return "?"
                val pos = offsets[idx]
                if (pos !in data.indices) return "?"
                val marker = data[pos].toInt() and 0xFF
                val type = (marker ushr 4) and 0x0F
                val info = marker and 0x0F
                return when (type) {
                    0x0 -> when (info) {
                        0x0 -> "null"
                        0x8 -> "false"
                        0x9 -> "true"
                        else -> "prim(0x%02X)".format(marker)
                    }
                    0x1 -> {
                        val byteCount = 1 shl info
                        readLongBE(data, pos + 1, byteCount).toString()
                    }
                    0x2 -> "real"
                    0x4 -> {
                        val (len, _) = readCount(data, pos, info)
                        "<data ${len}B>"
                    }
                    0x5 -> {
                        val (len, start) = readCount(data, pos, info)
                        "\"${String(data, start, len.coerceAtMost(data.size - start), StandardCharsets.US_ASCII)}\""
                    }
                    0x6 -> {
                        val (chars, start) = readCount(data, pos, info)
                        val byteLen = (chars * 2).coerceAtMost(data.size - start)
                        "\"${String(data, start, byteLen, StandardCharsets.UTF_16BE)}\""
                    }
                    0xA -> {
                        val (count, start) = readCount(data, pos, info)
                        val items = (0 until count.coerceAtMost(24)).map { i ->
                            val ref = readLongBE(data, start + i * objRefSize, objRefSize).toInt()
                            formatObj(ref, depth + 1)
                        }
                        "[${items.joinToString(", ")}]"
                    }
                    0xD -> {
                        val (count, start) = readCount(data, pos, info)
                        val valsStart = start + count * objRefSize
                        val pairs = (0 until count.coerceAtMost(48)).map { i ->
                            val kRef = readLongBE(data, start + i * objRefSize, objRefSize).toInt()
                            val vRef = readLongBE(data, valsStart + i * objRefSize, objRefSize).toInt()
                            "${formatObj(kRef, depth + 1)}=${formatObj(vRef, depth + 1)}"
                        }
                        "{${pairs.joinToString(", ")}}"
                    }
                    else -> "t0x%X".format(type)
                }
            }
            formatObj(topObject).take(1200)
        }.getOrElse { "<bplist decode error: ${it.message}>" }
    }

    fun parseKeySubtree(data: ByteArray, targetKey: String): String? {
        if (data.size < 40 || data[0] != 'b'.code.toByte()) return null
        return runCatching {
            val trailer = data.size - 32
            val offsetSize = data[trailer + 6].toInt() and 0xFF
            val objRefSize = data[trailer + 7].toInt() and 0xFF
            val numObjects = readLongBE(data, trailer + 8, 8).toInt()
            val topObject = readLongBE(data, trailer + 16, 8).toInt()
            val offsetTableOffset = readLongBE(data, trailer + 24, 8).toInt()
            val offsets = IntArray(numObjects) { i ->
                readLongBE(data, offsetTableOffset + i * offsetSize, offsetSize).toInt()
            }
            fun readStr(idx: Int): String? {
                if (idx !in offsets.indices) return null
                val pos = offsets[idx]
                val marker = data[pos].toInt() and 0xFF
                if ((marker ushr 4) != 0x5) return null
                val (len, start) = readCount(data, pos, marker and 0x0F)
                return String(data, start, len.coerceAtMost(data.size - start), StandardCharsets.US_ASCII)
            }
            fun formatObj(idx: Int, depth: Int = 0): String {
                if (depth > 8 || idx !in offsets.indices) return "?"
                val pos = offsets[idx]
                val marker = data[pos].toInt() and 0xFF
                val type = (marker ushr 4) and 0x0F
                val info = marker and 0x0F
                return when (type) {
                    0x0 -> if (info == 0x9) "true" else if (info == 0x8) "false" else "null"
                    0x1 -> readLongBE(data, pos + 1, 1 shl info).toString()
                    0x4 -> "<data ${readCount(data, pos, info).first}B>"
                    0x5 -> {
                        val (len, start) = readCount(data, pos, info)
                        "\"${String(data, start, len.coerceAtMost(data.size - start), StandardCharsets.US_ASCII)}\""
                    }
                    0xA -> {
                        val (count, start) = readCount(data, pos, info)
                        "[${(0 until count.coerceAtMost(16)).joinToString(", ") { i ->
                            formatObj(readLongBE(data, start + i * objRefSize, objRefSize).toInt(), depth + 1)
                        }}]"
                    }
                    0xD -> {
                        val (count, start) = readCount(data, pos, info)
                        val valsStart = start + count * objRefSize
                        "{${(0 until count.coerceAtMost(32)).joinToString(", ") { i ->
                            val kRef = readLongBE(data, start + i * objRefSize, objRefSize).toInt()
                            val vRef = readLongBE(data, valsStart + i * objRefSize, objRefSize).toInt()
                            "${formatObj(kRef, depth + 1)}=${formatObj(vRef, depth + 1)}"
                        }}}"
                    }
                    else -> "t0x%X".format(type)
                }
            }
            val pos = offsets[topObject]
            val marker = data[pos].toInt() and 0xFF
            if ((marker ushr 4) != 0xD) return@runCatching null
            val (count, start) = readCount(data, pos, marker and 0x0F)
            val valsStart = start + count * objRefSize
            for (i in 0 until count) {
                val kRef = readLongBE(data, start + i * objRefSize, objRefSize).toInt()
                if (readStr(kRef) == targetKey) {
                    val vRef = readLongBE(data, valsStart + i * objRefSize, objRefSize).toInt()
                    return@runCatching formatObj(vRef).take(900)
                }
            }
            null
        }.getOrNull()
    }

    fun parseFirstDisplayUuid(data: ByteArray): String? {
        val disp = parseKeySubtree(data, "displays") ?: return null
        val match = Regex(""""uuid"="([^"]+)"""").find(disp)
        return match?.groupValues?.get(1)
    }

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

/**
 * Pure-Kotlin Apple Binary Plist (bplist00) encoder supporting Dict, Array, String, Int/Long, Boolean, and ByteArray.
 */
private object MinimalBinaryPlistWriter {
    fun encode(root: Any): ByteArray {
        val objects = ArrayList<Any>()
        val childRefs = HashMap<Int, List<Int>>() // objIndex -> child ref indices

        fun collect(obj: Any): Int {
            val myIndex = objects.size
            objects.add(obj)
            when (obj) {
                is Map<*, *> -> {
                    val keyRefs = ArrayList<Int>(obj.size)
                    val valRefs = ArrayList<Int>(obj.size)
                    for ((k, v) in obj) {
                        if (k != null && v != null) {
                            keyRefs.add(collect(k.toString()))
                            valRefs.add(collect(v))
                        }
                    }
                    childRefs[myIndex] = keyRefs + valRefs
                }
                is List<*> -> {
                    val refs = ArrayList<Int>(obj.size)
                    for (item in obj) {
                        if (item != null) refs.add(collect(item))
                    }
                    childRefs[myIndex] = refs
                }
            }
            return myIndex
        }

        collect(root)
        val numObjects = objects.size
        val objRefSize = if (numObjects < 256) 1 else 2

        val body = ByteArrayOutputStream()
        body.write("bplist00".toByteArray(StandardCharsets.US_ASCII))
        val offsets = IntArray(numObjects)

        fun writeIntObject(out: ByteArrayOutputStream, value: Long) {
            when {
                value in 0L..0xFFL -> {
                    out.write(0x10)
                    out.write(value.toInt() and 0xFF)
                }
                value in 0L..0xFFFFL -> {
                    out.write(0x11)
                    out.write((value ushr 8).toInt() and 0xFF)
                    out.write(value.toInt() and 0xFF)
                }
                value in 0L..0x7FFF_FFFFL -> {
                    out.write(0x12)
                    for (shift in intArrayOf(24, 16, 8, 0)) {
                        out.write((value ushr shift).toInt() and 0xFF)
                    }
                }
                else -> {
                    out.write(0x13)
                    for (shift in intArrayOf(56, 48, 40, 32, 24, 16, 8, 0)) {
                        out.write((value ushr shift).toInt() and 0xFF)
                    }
                }
            }
        }

        fun writeTypeAndCount(out: ByteArrayOutputStream, typeHighNibble: Int, count: Int) {
            if (count < 15) {
                out.write((typeHighNibble shl 4) or count)
            } else {
                out.write((typeHighNibble shl 4) or 0x0F)
                writeIntObject(out, count.toLong())
            }
        }

        fun writeRef(out: ByteArrayOutputStream, ref: Int) {
            if (objRefSize == 1) {
                out.write(ref and 0xFF)
            } else {
                out.write((ref ushr 8) and 0xFF)
                out.write(ref and 0xFF)
            }
        }

        for (i in 0 until numObjects) {
            offsets[i] = body.size()
            when (val obj = objects[i]) {
                is Boolean -> body.write(if (obj) 0x09 else 0x08)
                is Int -> writeIntObject(body, obj.toLong())
                is Long -> writeIntObject(body, obj)
                is ByteArray -> {
                    writeTypeAndCount(body, 0x4, obj.size)
                    body.write(obj)
                }
                is String -> {
                    val bytes = obj.toByteArray(StandardCharsets.US_ASCII)
                    writeTypeAndCount(body, 0x5, bytes.size)
                    body.write(bytes)
                }
                is List<*> -> {
                    val refs = childRefs[i].orEmpty()
                    writeTypeAndCount(body, 0xA, refs.size)
                    for (r in refs) writeRef(body, r)
                }
                is Map<*, *> -> {
                    val refs = childRefs[i].orEmpty()
                    val count = refs.size / 2
                    writeTypeAndCount(body, 0xD, count)
                    for (r in refs) writeRef(body, r)
                }
                else -> {
                    val bytes = obj.toString().toByteArray(StandardCharsets.US_ASCII)
                    writeTypeAndCount(body, 0x5, bytes.size)
                    body.write(bytes)
                }
            }
        }

        val offsetTableOffset = body.size()
        val offsetSize = when {
            offsetTableOffset < 256 -> 1
            offsetTableOffset < 65536 -> 2
            else -> 4
        }
        for (off in offsets) {
            when (offsetSize) {
                1 -> body.write(off and 0xFF)
                2 -> {
                    body.write((off ushr 8) and 0xFF)
                    body.write(off and 0xFF)
                }
                else -> {
                    body.write((off ushr 24) and 0xFF)
                    body.write((off ushr 16) and 0xFF)
                    body.write((off ushr 8) and 0xFF)
                    body.write(off and 0xFF)
                }
            }
        }

        // 32-byte bplist00 trailer
        val trailer = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
        trailer.put(ByteArray(6)) // unused
        trailer.put(offsetSize.toByte())
        trailer.put(objRefSize.toByte())
        trailer.putLong(numObjects.toLong())
        trailer.putLong(0L) // topObject = 0
        trailer.putLong(offsetTableOffset.toLong())
        body.write(trailer.array())

        return body.toByteArray()
    }
}
