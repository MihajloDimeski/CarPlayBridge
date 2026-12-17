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
        const val EXTRA_LOCAL_SELFTEST = "extra_local_selftest"
        const val EXTRA_SSID_OVERRIDE = "extra_ssid_override"
        const val EXTRA_PASS_OVERRIDE = "extra_pass_override"
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pipelineJob: Job? = null

    private var iap2Client: Iap2BluetoothClient? = null
    private var wifiBinder: HeadUnitWifiBinder? = null
    private var rtspSession: CarPlayRtspSession? = null
    private var videoSocket: Socket? = null
    private var videoEncoder: VideoStreamEncoder? = null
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
                val useAirPlayFraming = intent.getBooleanExtra(EXTRA_USE_AIRPLAY_FRAMING, false)
                val localSelfTest = intent.getBooleanExtra(EXTRA_LOCAL_SELFTEST, false)
                val ssidOverride = intent.getStringExtra(EXTRA_SSID_OVERRIDE)?.trim()?.takeIf { it.isNotEmpty() }
                val passOverride = intent.getStringExtra(EXTRA_PASS_OVERRIDE)?.trim()?.takeIf { it.isNotEmpty() }

                val hasProjectionGrant = !useDashboard && resultCode == Activity.RESULT_OK && projectionData != null
                startForegroundWithTypes(
                    statusText = if (localSelfTest) "Running Local Loopback Self-Test..." else "Starting CarPlay Bridge pipeline...",
                    includeMediaProjection = hasProjectionGrant
                )

                startBridgePipeline(
                    resultCode = resultCode,
                    projectionData = projectionData,
                    useDashboard = useDashboard || localSelfTest,
                    framingMode = if (useAirPlayFraming) VideoFramingMode.AIRPLAY_128B_AVCC else VideoFramingMode.ANNEX_B_RAW,
                    localSelfTest = localSelfTest,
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
        localSelfTest: Boolean,
        ssidOverride: String?,
        passOverride: String?
    ) {
        stopBridgePipeline()

        if (!useDashboard && resultCode == Activity.RESULT_OK && projectionData != null) {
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
                stage = BridgeStage.CONNECTING_BT,
                detail = "Connecting BT RFCOMM to ${Iap2BluetoothClient.HEAD_UNIT_MAC}...",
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
                    // Step 1: Bluetooth RFCOMM + iAP2 Bootstrap (unless SSID override explicitly skips BT wait)
                    var credentials: HeadUnitWifiCredentials? = null
                    if (ssidOverride != null) {
                        BridgeLog.i(
                            LOG_TAG,
                            "Manual SSID override provided ('$ssidOverride'); still attempting BT iAP2 probe first..."
                        )
                    }

                    val btClient = Iap2BluetoothClient(this@BridgeForegroundService)
                    iap2Client = btClient
                    updateNotification("BT iAP2: Connecting to ${Iap2BluetoothClient.HEAD_UNIT_MAC}...")

                    try {
                        credentials = btClient.bootstrapWifiCredentials(
                            macAddress = Iap2BluetoothClient.HEAD_UNIT_MAC,
                            handshakeTimeoutMs = if (ssidOverride != null) 6_000L else 18_000L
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
                    } catch (btEx: Exception) {
                        if (ssidOverride == null) {
                            throw btEx
                        }
                        BridgeLog.w(
                            LOG_TAG,
                            "BT iAP2 failed (${btEx.message}), proceeding with manual SSID override '$ssidOverride'"
                        )
                    }

                    val targetSsid = ssidOverride ?: credentials?.ssid
                    val targetPass = passOverride ?: credentials?.passphrase
                    val targetBssid = if (targetSsid == null) Iap2BluetoothClient.HEAD_UNIT_WIFI_BSSID else null

                    // Step 2: Bind SoftAP Wi-Fi via WifiNetworkSpecifier without losing cellular data
                    BridgeStateBus.update {
                        it.copy(
                            stage = BridgeStage.CONNECTING_WIFI,
                            detail = "Binding SoftAP Wi-Fi (${targetSsid ?: "carplaywifi_*"})...",
                            ssid = targetSsid ?: "carplaywifi_*"
                        )
                    }
                    updateNotification("Wi-Fi: Binding to ${targetSsid ?: "carplaywifi_*"}...")

                    val binder = HeadUnitWifiBinder(this@BridgeForegroundService)
                    wifiBinder = binder
                    boundNetwork = binder.bindToHeadUnitWifi(
                        ssid = targetSsid,
                        passphrase = targetPass,
                        bssid = targetBssid
                    )

                    BridgeStateBus.update {
                        it.copy(
                            stage = BridgeStage.WIFI_BOUND,
                            detail = "Wi-Fi bound (${boundNetwork.localIp ?: "?"} -> ${boundNetwork.gatewayIp})",
                            headUnitIp = boundNetwork.gatewayIp
                        )
                    }
                }

                // Step 3: CarPlay / AirPlay RTSP Control Session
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
                BridgeLog.i(LOG_TAG, "Bridge pipeline cancelled cleanly")
            } catch (e: Exception) {
                BridgeLog.e(LOG_TAG, "Bridge pipeline error", e)
                BridgeStateBus.update {
                    it.copy(
                        stage = BridgeStage.ERROR,
                        detail = "Error: ${e.message ?: e.javaClass.simpleName}",
                        isRunning = false
                    )
                }
                updateNotification("Bridge error: ${e.message ?: "check logs"}")
            } finally {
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

    private fun stopBridgePipeline() {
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
