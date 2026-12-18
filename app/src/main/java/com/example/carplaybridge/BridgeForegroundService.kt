package com.example.carplaybridge

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

class BridgeForegroundService : Service() {

    companion object {
        private const val LOG_TAG = "Service"
        private const val NOTIFICATION_CHANNEL_ID = "carplay_bridge_channel"
        private const val NOTIFICATION_ID = 7090

        const val ACTION_START = "com.example.carplaybridge.action.START"
        const val ACTION_STOP = "com.example.carplaybridge.action.STOP"

        const val EXTRA_PROJECTION_RESULT_CODE = "extra_projection_result_code"
        const val EXTRA_PROJECTION_DATA = "extra_projection_data"
        const val EXTRA_USE_DASHBOARD = "extra_use_dashboard"
        const val EXTRA_USE_AIRPLAY_FRAMING = "extra_use_airplay_framing"
        const val EXTRA_USE_MFI_ENCRYPTION = "extra_use_mfi_encryption"
        const val EXTRA_ENABLE_AUDIO = "extra_enable_audio"
        const val EXTRA_AUDIO_CIPHER = "extra_audio_cipher"
        const val EXTRA_USE_ZERO_KEY_AES = "extra_use_zero_key_aes"
        const val EXTRA_CONFIG_FLAGS = "extra_config_flags"
        const val EXTRA_FRAME_FLAGS = "extra_frame_flags"
        const val EXTRA_DELAY_VIDEO_SEC = "extra_delay_video_sec"
        const val EXTRA_FRAMING_MODE = "extra_framing_mode"
        const val EXTRA_USE_ZERO_TS = "extra_use_zero_ts"
        const val EXTRA_LOCAL_SELFTEST = "extra_local_selftest"
        const val EXTRA_SKIP_BT_IAP2 = "extra_skip_bt_iap2"
        const val EXTRA_IAP2_SERVER_ONLY = "extra_iap2_server_only"
        const val EXTRA_SSID_OVERRIDE = "extra_ssid_override"
        const val EXTRA_PASS_OVERRIDE = "extra_pass_override"
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionGeneration = AtomicLong(0L)
    private var pipelineJob: Job? = null

    private var iap2Client: Iap2BluetoothClient? = null
    private var wifiBinder: HeadUnitWifiBinder? = null
    private var rtspSession: CarPlayRtspSession? = null
    private var videoSocket: Socket? = null
    private var videoEncoder: VideoStreamEncoder? = null
    private var audioStreamer: CarPlayAudioStreamer? = null
    private var mediaProjection: MediaProjection? = null
    private var mockServer: LocalMockAirPlayServer? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                BridgeLog.i(LOG_TAG, "Received ACTION_STOP; shutting down CarPlay bridge")
                stopBridgePipeline()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_PROJECTION_RESULT_CODE, Activity.RESULT_CANCELED)
                val projectionData: Intent? =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
                    }
                val useDashboard = intent.getBooleanExtra(EXTRA_USE_DASHBOARD, false)
                val useAirPlayFraming = intent.getBooleanExtra(EXTRA_USE_AIRPLAY_FRAMING, true)
                val useMfiEncryption = intent.getBooleanExtra(EXTRA_USE_MFI_ENCRYPTION, false)
                val enableAudio = intent.getBooleanExtra(EXTRA_ENABLE_AUDIO, true)
                val audioCipher = intent.getStringExtra(EXTRA_AUDIO_CIPHER) ?: "none"
                val useZeroKeyAes = intent.getBooleanExtra(EXTRA_USE_ZERO_KEY_AES, true)
                val configFlags = if (intent.hasExtra(EXTRA_CONFIG_FLAGS)) {
                    intent.getIntExtra(EXTRA_CONFIG_FLAGS, 0x04)
                } else {
                    null
                }
                val frameFlags = intent.getIntExtra(EXTRA_FRAME_FLAGS, 0x00)
                val delayVideoSec = intent.getIntExtra(EXTRA_DELAY_VIDEO_SEC, 0)
                val useZeroTs = intent.getBooleanExtra(EXTRA_USE_ZERO_TS, false)
                val framingModeOverride = intent.getStringExtra(EXTRA_FRAMING_MODE)?.lowercase()
                val resolvedFraming = when (framingModeOverride) {
                    "raw", "annexb" -> VideoFramingMode.ANNEX_B_RAW
                    "annexb128" -> VideoFramingMode.AIRPLAY_128B_ANNEXB
                    "avcc" -> VideoFramingMode.AIRPLAY_128B_AVCC
                    else -> if (useAirPlayFraming) VideoFramingMode.AIRPLAY_128B_AVCC else VideoFramingMode.ANNEX_B_RAW
                }
                val localSelfTest = intent.getBooleanExtra(EXTRA_LOCAL_SELFTEST, false)
                val skipBtIap2 = intent.getBooleanExtra(EXTRA_SKIP_BT_IAP2, false)
                val iap2ServerOnly = intent.getBooleanExtra(EXTRA_IAP2_SERVER_ONLY, false)
                val ssidOverride = intent.getStringExtra(EXTRA_SSID_OVERRIDE)?.trim()?.takeIf { it.isNotEmpty() }
                val passOverride = intent.getStringExtra(EXTRA_PASS_OVERRIDE)?.trim()?.takeIf { it.isNotEmpty() }

                val hasProjectionGrant = resultCode == Activity.RESULT_OK && projectionData != null
                startForegroundWithTypes(
                    statusText = if (localSelfTest) "Running Local Loopback Self-Test..." else "Starting CarPlay Bridge pipeline...",
                    includeMediaProjection = hasProjectionGrant
                )

                startBridgePipeline(
                    resultCode = resultCode,
                    projectionData = projectionData,
                    useDashboard = useDashboard || localSelfTest,
                    framingMode = resolvedFraming,
                    useMfiEncryption = useMfiEncryption,
                    enableAudio = enableAudio,
                    audioCipher = audioCipher,
                    useZeroKeyAes = useZeroKeyAes,
                    configFlags = configFlags,
                    frameFlags = frameFlags,
                    delayVideoSec = delayVideoSec,
                    useZeroTs = useZeroTs,
                    localSelfTest = localSelfTest,
                    skipBtIap2 = skipBtIap2,
                    iap2ServerOnly = iap2ServerOnly,
                    ssidOverride = ssidOverride,
                    passOverride = passOverride
                )
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopBridgePipeline()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startBridgePipeline(
        resultCode: Int,
        projectionData: Intent?,
        useDashboard: Boolean,
        framingMode: VideoFramingMode,
        useMfiEncryption: Boolean,
        enableAudio: Boolean,
        audioCipher: String,
        useZeroKeyAes: Boolean,
        configFlags: Int?,
        frameFlags: Int,
        delayVideoSec: Int,
        useZeroTs: Boolean,
        localSelfTest: Boolean,
        skipBtIap2: Boolean,
        iap2ServerOnly: Boolean,
        ssidOverride: String?,
        passOverride: String?
    ) {
        stopBridgePipeline()
        val myGeneration = sessionGeneration.incrementAndGet()

        if (resultCode == Activity.RESULT_OK && projectionData != null) {
            val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mpManager.getMediaProjection(resultCode, projectionData)
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    BridgeLog.w(LOG_TAG, "MediaProjection revoked/stopped by system")
                    stopBridgePipeline()
                }
            }, null)
            mediaProjection = projection
        }

        BridgeStateBus.update {
            it.copy(
                stage = if (skipBtIap2 || localSelfTest) BridgeStage.CONNECTING_WIFI else BridgeStage.CONNECTING_BT,
                detail = when {
                    localSelfTest -> "Starting Local Loopback Self-Test..."
                    skipBtIap2 -> "Skipping BT iAP2; binding SoftAP Wi-Fi (${ssidOverride ?: "carplaywifi_*"})..."
                    else -> "Connecting BT RFCOMM to ${Iap2BluetoothClient.HEAD_UNIT_MAC}..."
                },
                isRunning = true,
                fps = 0f,
                bitrateKbps = 0
            )
        }

        pipelineJob = serviceScope.launch {
            try {
                val boundNetwork: BoundHeadUnitNetwork
                val preferredRtspPort: Int?

                if (localSelfTest) {
                    BridgeLog.i(LOG_TAG, "Starting Local Loopback Self-Test (in-process 7090P airplayd mock)")
                    val mock = LocalMockAirPlayServer()
                    mock.start(serviceScope)
                    mockServer = mock
                    preferredRtspPort = mock.controlPort
                    boundNetwork = HeadUnitWifiBinder.createLoopbackNetwork()
                    BridgeStateBus.update {
                        it.copy(
                            stage = BridgeStage.WIFI_BOUND,
                            detail = "Loopback self-test ready (127.0.0.1:${mock.controlPort})",
                            ssid = "loopback-mock",
                            headUnitIp = "127.0.0.1"
                        )
                    }
                } else {
                    preferredRtspPort = null
                    val binder = HeadUnitWifiBinder(this@BridgeForegroundService)
                    wifiBinder = binder

                    // Step 1: Bluetooth RFCOMM + iAP2 Bootstrap (unless Direct Wi-Fi Skip BT is enabled)
                    var credentials: HeadUnitWifiCredentials? = null
                    if (skipBtIap2) {
                        BridgeLog.i(
                            LOG_TAG,
                            "Direct Wi-Fi mode enabled: skipping BT iAP2 and binding directly to SoftAP (${ssidOverride ?: "carplaywifi_*"})"
                        )
                        BridgeStateBus.update {
                            it.copy(
                                stage = BridgeStage.BT_READY,
                                detail = "BT iAP2 skipped (Direct Wi-Fi mode)"
                            )
                        }
                    } else {
                        if (ssidOverride != null) {
                            BridgeLog.i(
                                LOG_TAG,
                                "Manual SSID override provided ('$ssidOverride'); attempting BT iAP2 probe first..."
                            )
                        }

                        val btClient = Iap2BluetoothClient(this@BridgeForegroundService)
                        iap2Client = btClient
                        updateNotification("BT iAP2: Connecting to ${Iap2BluetoothClient.HEAD_UNIT_MAC}...")

                        try {
                            credentials = btClient.bootstrapWifiCredentials(
                                macAddress = Iap2BluetoothClient.HEAD_UNIT_MAC,
                                handshakeTimeoutMs = if (ssidOverride != null) 6_000L else 18_000L,
                                iap2ServerOnly = iap2ServerOnly
                            )
                            BridgeStateBus.update {
                                it.copy(
                                    stage = BridgeStage.BT_READY,
                                    detail = if (credentials != null) {
                                        "iAP2 ready: SSID=${credentials.ssid}"
                                    } else {
                                        "BT RFCOMM probed; continuing to SoftAP match"
                                    }
                                )
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (btEx: Exception) {
                            val existingSoftAp = binder.findExistingSoftApNetwork()
                            if (existingSoftAp != null) {
                                BridgeLog.w(
                                    LOG_TAG,
                                    "BT iAP2 unavailable (${btEx.message}), but SoftAP Wi-Fi is already active (${existingSoftAp.localIp} -> ${existingSoftAp.gatewayIp}); falling back to direct Wi-Fi"
                                )
                            } else if (ssidOverride != null) {
                                BridgeLog.w(
                                    LOG_TAG,
                                    "BT iAP2 failed (${btEx.message}), proceeding with manual SSID override '$ssidOverride'"
                                )
                            } else {
                                throw btEx
                            }
                        }
                    }

                    val targetSsid = credentials?.ssid ?: ssidOverride
                    // 7090P SoftAP always uses WPA2 passphrase "12345678" if not overridden
                    val targetPass = credentials?.passphrase ?: passOverride ?: if (skipBtIap2) "12345678" else null
                    val targetBssid = credentials?.bssid

                    if (targetPass.isNullOrBlank() && binder.findExistingSoftApNetwork() == null) {
                        throw java.io.IOException(
                            "No WPA2 passphrase received from 7090P over BT (WPP/iAP2). " +
                                "Android's Wi-Fi specifier cannot match WPA2-PSK carplaywifi_* without a passphrase. " +
                                "Check 7090P mode (CarPlay/AA) or enter SSID+passphrase override."
                        )
                    }

                    // Step 2-4 with 1 automatic reconnect if HyperOS/Mi Cloud bounces wlan0 on first connect
                    var attempt = 0
                    while (true) {
                        attempt++
                        val attemptStartMs = System.currentTimeMillis()
                        try {
                            // Step 2: Bind SoftAP Wi-Fi (reusing active 192.168.43.x if connected, else WifiNetworkSpecifier)
                            BridgeStateBus.update {
                                it.copy(
                                    stage = BridgeStage.CONNECTING_WIFI,
                                    detail = if (attempt == 1) {
                                        "Binding SoftAP Wi-Fi (${targetSsid ?: "carplaywifi_*"})..."
                                    } else {
                                        "Re-binding SoftAP Wi-Fi (${targetSsid ?: "carplaywifi_*"}) after Wi-Fi bounce..."
                                    },
                                    ssid = targetSsid ?: "carplaywifi_*"
                                )
                            }
                            updateNotification("Wi-Fi: Binding to ${targetSsid ?: "carplaywifi_*"}...")

                            // The 7090P re-rolls its carplaywifi_XXXX name after any dropped session,
                            // so retries must match by prefix instead of the stale exact SSID.
                            val currentBound = binder.bindToHeadUnitWifi(
                                ssid = if (attempt == 1) targetSsid else null,
                                passphrase = targetPass,
                                bssid = targetBssid
                            )

                            BridgeStateBus.update {
                                it.copy(
                                    stage = BridgeStage.WIFI_BOUND,
                                    detail = "Wi-Fi bound (${currentBound.localIp ?: "?"} -> ${currentBound.gatewayIp})",
                                    headUnitIp = currentBound.gatewayIp
                                )
                            }

                            // Step 3: CarPlay / AirPlay RTSP Control Session
                            BridgeStateBus.update {
                                it.copy(
                                    stage = BridgeStage.CONNECTING_RTSP,
                                    detail = "Negotiating airplayd RTSP on ${currentBound.gatewayIp}:${preferredRtspPort ?: 7000}..."
                                )
                            }
                            updateNotification("RTSP: Handshaking with ${currentBound.gatewayIp}:${preferredRtspPort ?: 7000}...")

                            val rtsp = CarPlayRtspSession(
                                boundNetwork = currentBound,
                                onTouchEvent = { touchEvent ->
                                    TouchEventBridge.dispatchCarPlayTouch(touchEvent)
                                }
                            )
                            rtspSession = rtsp
                            val negotiated = rtsp.negotiateSession(
                                scope = serviceScope,
                                hostIp = currentBound.gatewayIp,
                                preferredPort = preferredRtspPort,
                                useMfiEncryption = useMfiEncryption,
                                useZeroKeyAes = useZeroKeyAes,
                                enableAudioStream = enableAudio
                            )

                            BridgeStateBus.update {
                                it.copy(
                                    stage = BridgeStage.RTSP_READY,
                                    detail = "RTSP ready: video=${negotiated.host}:${negotiated.videoDataPort} hid=${negotiated.hidPort ?: "none"}",
                                    rtspPort = negotiated.controlPort,
                                    videoPort = negotiated.videoDataPort,
                                    hidPort = negotiated.hidPort
                                )
                            }

                            if (delayVideoSec > 0) {
                                BridgeLog.i(LOG_TAG, "Diagnostic delay_video_sec=$delayVideoSec: holding before opening video dataPort...")
                                kotlinx.coroutines.delay(delayVideoSec * 1000L)
                            }

                            // Step 3b: Start CarPlay Main Audio UDP RTP streamer (type=100) to 7090P speakers
                            negotiated.audioDataPort?.takeIf { it in 1..65535 }?.let { audioPort ->
                                val streamer = CarPlayAudioStreamer(this@BridgeForegroundService, currentBound)
                                audioStreamer = streamer
                                val useRawAudioKey = audioCipher.startsWith("raw_")
                                streamer.start(
                                    scope = serviceScope,
                                    hostIp = negotiated.host,
                                    audioDataPort = audioPort,
                                    mediaProjection = mediaProjection,
                                    aesKey = if (useRawAudioKey) negotiated.rawAesKey else negotiated.audioAesKey,
                                    aesIv = if (useRawAudioKey) negotiated.rawAesIv else negotiated.audioAesIv,
                                    mode = audioCipher
                                )
                            }

                            // Step 4: Open negotiated TCP video socket + start 1152x432 H.264 Baseline streaming
                            val vSocket = rtsp.openVideoStreamSocket(negotiated.host, negotiated.videoDataPort)
                            videoSocket = vSocket

                            BridgeStateBus.update {
                                it.copy(
                                    stage = BridgeStage.STREAMING,
                                    detail = "Streaming 1152x432@30 H.264 (${framingMode.name}) -> ${negotiated.host}:${negotiated.videoDataPort}"
                                )
                            }
                            updateNotification("Streaming 1152x432 H.264 -> ${negotiated.host}:${negotiated.videoDataPort}")

                            val encoder = VideoStreamEncoder(this@BridgeForegroundService)
                            videoEncoder = encoder
                            encoder.startAndStream(
                                outputStream = vSocket.getOutputStream(),
                                mediaProjection = mediaProjection,
                                useCarDashboardPresentation = useDashboard,
                                framingMode = framingMode,
                                streamAesKey = negotiated.streamAesKey,
                                streamAesIv = negotiated.streamAesIv,
                                zeroTimestamp = useZeroTs || negotiated.useZeroTimestamp,
                                configFlags = configFlags,
                                frameFlags = frameFlags
                            )
                            break
                        } catch (ioEx: java.io.IOException) {
                            val elapsed = System.currentTimeMillis() - attemptStartMs
                            val isWifiBounce = ioEx is java.net.SocketException ||
                                (ioEx.message?.contains("abort", ignoreCase = true) == true) ||
                                (ioEx.message?.contains("reset", ignoreCase = true) == true)
                            if (attempt == 1 && isWifiBounce && elapsed < 15_000L && targetSsid != null) {
                                BridgeLog.w(
                                    LOG_TAG,
                                    "First-connect Wi-Fi bounce detected (${ioEx.message}) after ${elapsed}ms; auto-reconnecting to '$targetSsid'..."
                                )
                                runCatching { audioStreamer?.close() }
                                runCatching { videoEncoder?.close() }
                                runCatching { videoSocket?.close() }
                                runCatching { rtspSession?.close() }
                                runCatching { wifiBinder?.release() }
                                audioStreamer = null
                                videoEncoder = null
                                videoSocket = null
                                rtspSession = null
                                kotlinx.coroutines.delay(1_500L)
                                continue
                            }
                            throw ioEx
                        }
                    }
                    return@launch
                }

                // Local Self-Test Path (Steps 3-4 against loopback MockHeadUnitServer)
                BridgeStateBus.update {
                    it.copy(
                        stage = BridgeStage.CONNECTING_RTSP,
                        detail = "Negotiating airplayd RTSP on ${boundNetwork.gatewayIp}:${preferredRtspPort ?: 7000}..."
                    )
                }
                updateNotification("RTSP: Handshaking with ${boundNetwork.gatewayIp}:${preferredRtspPort ?: 7000}...")

                val rtsp = CarPlayRtspSession(
                    boundNetwork = boundNetwork,
                    onTouchEvent = { touchEvent ->
                        TouchEventBridge.dispatchCarPlayTouch(touchEvent)
                    }
                )
                rtspSession = rtsp
                val negotiated = rtsp.negotiateSession(
                    scope = serviceScope,
                    hostIp = boundNetwork.gatewayIp,
                    preferredPort = preferredRtspPort
                )

                BridgeStateBus.update {
                    it.copy(
                        stage = BridgeStage.RTSP_READY,
                        detail = "RTSP ready: video=${negotiated.host}:${negotiated.videoDataPort} hid=${negotiated.hidPort ?: "none"}",
                        rtspPort = negotiated.controlPort,
                        videoPort = negotiated.videoDataPort,
                        hidPort = negotiated.hidPort
                    )
                }

                // Step 4: Open negotiated TCP video socket + start 1152x432 H.264 Baseline streaming
                val vSocket = rtsp.openVideoStreamSocket(negotiated.host, negotiated.videoDataPort)
                videoSocket = vSocket

                BridgeStateBus.update {
                    it.copy(
                        stage = BridgeStage.STREAMING,
                        detail = "Streaming 1152x432@30 H.264 (${framingMode.name}) -> ${negotiated.host}:${negotiated.videoDataPort}"
                    )
                }
                updateNotification("Streaming 1152x432 H.264 -> ${negotiated.host}:${negotiated.videoDataPort}")

                val encoder = VideoStreamEncoder(this@BridgeForegroundService)
                videoEncoder = encoder
                encoder.startAndStream(
                    outputStream = vSocket.getOutputStream(),
                    mediaProjection = mediaProjection,
                    useCarDashboardPresentation = useDashboard,
                    framingMode = framingMode
                )
            } catch (_: CancellationException) {
                BridgeLog.i(LOG_TAG, "Bridge pipeline cancelled cleanly (gen=$myGeneration)")
            } catch (e: Exception) {
                if (sessionGeneration.get() == myGeneration) {
                    BridgeLog.e(LOG_TAG, "Bridge pipeline error", e)
                    BridgeStateBus.update {
                        it.copy(
                            stage = BridgeStage.ERROR,
                            detail = "Error: ${e.message ?: e.javaClass.simpleName}",
                            isRunning = false
                        )
                    }
                    updateNotification("Bridge error: ${e.message ?: "check logs"}")
                } else {
                    BridgeLog.d(LOG_TAG, "Ignoring stale pipeline error from superseded gen=$myGeneration: ${e.message}")
                }
            } finally {
                if (sessionGeneration.get() == myGeneration) {
                    cleanupResources()
                    if (BridgeStateBus.status.value.stage != BridgeStage.ERROR) {
                        BridgeStateBus.update {
                            it.copy(
                                stage = BridgeStage.IDLE,
                                detail = "Stopped — Ready to connect to ${Iap2BluetoothClient.HEAD_UNIT_MAC}",
                                isRunning = false,
                                fps = 0f,
                                bitrateKbps = 0
                            )
                        }
                    }
                }
            }
        }
    }

    private fun stopBridgePipeline() {
        sessionGeneration.incrementAndGet()
        pipelineJob?.cancel()
        pipelineJob = null
        cleanupResources()
        BridgeStateBus.update {
            it.copy(
                stage = BridgeStage.IDLE,
                detail = "Stopped — Ready to connect to ${Iap2BluetoothClient.HEAD_UNIT_MAC}",
                isRunning = false,
                fps = 0f,
                bitrateKbps = 0
            )
        }
    }

    private fun cleanupResources() {
        runCatching { audioStreamer?.close() }
        audioStreamer = null
        runCatching { videoEncoder?.close() }
        videoEncoder = null
        runCatching { videoSocket?.close() }
        videoSocket = null
        runCatching { rtspSession?.close() }
        rtspSession = null
        runCatching { mockServer?.close() }
        mockServer = null
        runCatching { wifiBinder?.close() }
        wifiBinder = null
        runCatching { iap2Client?.close() }
        iap2Client = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
    }

    private fun startForegroundWithTypes(statusText: String, includeMediaProjection: Boolean) {
        val notification = buildNotification(statusText)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            if (includeMediaProjection) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            types
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
    }

    private fun updateNotification(statusText: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, BridgeForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_car)
            .setContentTitle("CarPlay Bridge (7090P)")
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }
}
