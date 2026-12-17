package com.example.carplaybridge

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.carplaybridge.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val denied = results.filterValues { !it }.keys
        if (denied.isEmpty()) {
            BridgeLog.i("UI", "All runtime permissions granted")
            Toast.makeText(this, "Permissions granted", Toast.LENGTH_SHORT).show()
        } else {
            BridgeLog.w("UI", "Denied permissions: ${denied.joinToString()}")
            Toast.makeText(this, "Missing: ${denied.joinToString()}", Toast.LENGTH_LONG).show()
        }
        updatePermissionButtonState()
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            BridgeLog.i("UI", "MediaProjection consent granted; starting BridgeForegroundService")
            launchBridgeService(
                resultCode = result.resultCode,
                projectionData = result.data,
                useDashboard = false
            )
        } else {
            BridgeLog.w("UI", "MediaProjection consent cancelled by user")
            Toast.makeText(this, "Screen capture consent required for mirror mode", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupControls()
        observeTelemetry()
        updatePermissionButtonState()

        BridgeLog.i(
            "UI",
            "CarPlayBridge initialized (pkg=$packageName, SDK=${Build.VERSION.SDK_INT}, target=7090P / ${Iap2BluetoothClient.HEAD_UNIT_MAC})"
        )
        handleLaunchIntentExtras(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntentExtras(intent)
    }

    private fun handleLaunchIntentExtras(launchIntent: Intent?) {
        if (launchIntent == null) return
        val autoSelfTest = launchIntent.getBooleanExtra("autostart_selftest", false)
        if (autoSelfTest) {
            BridgeLog.i("UI", "autostart_selftest active -> launching local loopback RTSP+Encoder self-test")
            launchBridgeService(
                resultCode = Activity.RESULT_CANCELED,
                projectionData = null,
                useDashboard = true,
                localSelfTest = true
            )
            return
        }
        val autoStart = launchIntent.getBooleanExtra("autostart_bridge", false)
        if (!autoStart) return
        val useDashboard = launchIntent.getBooleanExtra("use_dashboard", true)
        binding.cbDashboardMode.isChecked = useDashboard
        if (launchIntent.hasExtra("skip_bt")) {
            binding.cbSkipBt.isChecked = launchIntent.getBooleanExtra("skip_bt", false)
        }
        if (launchIntent.hasExtra("iap2_server_only")) {
            binding.cbIap2ServerMode.isChecked = launchIntent.getBooleanExtra("iap2_server_only", false)
        }
        if (launchIntent.hasExtra("use_airplay_framing")) {
            binding.cbAirPlayFraming.isChecked = launchIntent.getBooleanExtra("use_airplay_framing", true)
        }
        val useMfiEnc = launchIntent.getBooleanExtra("use_mfi_enc", false)
        val useZeroKeyAes = launchIntent.getBooleanExtra("use_zero_key_aes", true)
        val configFlags = if (launchIntent.hasExtra("config_flags")) {
            launchIntent.getIntExtra("config_flags", 0x04)
        } else {
            null
        }
        val frameFlags = launchIntent.getIntExtra("frame_flags", 0x00)
        val delayVideoSec = launchIntent.getIntExtra("delay_video_sec", 0)
        val framingMode = launchIntent.getStringExtra("framing_mode")
        val useZeroTs = launchIntent.getBooleanExtra("use_zero_ts", false)
        val ssid = launchIntent.getStringExtra("ssid_override")
        val pass = launchIntent.getStringExtra("pass_override")
        if (!ssid.isNullOrBlank()) binding.etSsidOverride.setText(ssid)
        if (!pass.isNullOrBlank()) binding.etPassOverride.setText(pass)

        val missing = missingRuntimePermissions()
        if (missing.isNotEmpty()) {
            BridgeLog.w("UI", "autostart_bridge skipped; missing permissions: ${missing.joinToString()}")
            return
        }
        if (useDashboard) {
            BridgeLog.i("UI", "autostart_bridge active -> launching BridgeForegroundService (dashboard mode, mfiEnc=$useMfiEnc, zeroKeyAes=$useZeroKeyAes, framing=${framingMode ?: "default"}, zeroTs=$useZeroTs, cfgFlags=$configFlags, frmFlags=$frameFlags)")
            launchBridgeService(
                resultCode = Activity.RESULT_CANCELED,
                projectionData = null,
                useDashboard = true,
                localSelfTest = false,
                useMfiEncryption = useMfiEnc,
                useZeroKeyAes = useZeroKeyAes,
                configFlags = configFlags,
                frameFlags = frameFlags,
                delayVideoSec = delayVideoSec,
                framingMode = framingMode,
                useZeroTs = useZeroTs
            )
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionButtonState()
    }

    private fun setupControls() {
        binding.btnPermissions.setOnClickListener {
            requestMissingPermissions()
        }

        binding.btnToggleBridge.setOnClickListener {
            if (BridgeStateBus.status.value.isRunning) {
                stopBridgeService()
            } else {
                startBridgeFlow()
            }
        }

        binding.btnSelfTest.setOnClickListener {
            if (BridgeStateBus.status.value.isRunning) {
                stopBridgeService()
            } else {
                BridgeLog.i("UI", "Starting Local Loopback Self-Test (Mock 7090P + 1152x432 Encoder)")
                launchBridgeService(
                    resultCode = Activity.RESULT_CANCELED,
                    projectionData = null,
                    useDashboard = true,
                    localSelfTest = true
                )
            }
        }

        binding.btnClearLog.setOnClickListener {
            BridgeLog.clear()
        }

        binding.btnCopyLog.setOnClickListener {
            val allText = BridgeLog.logs.value.joinToString("\n")
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("CarPlayBridge Logs", allText))
            Toast.makeText(this, "Copied ${BridgeLog.logs.value.size} log lines", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startBridgeFlow() {
        val missing = missingRuntimePermissions()
        if (missing.isNotEmpty()) {
            BridgeLog.w("UI", "Requesting missing permissions before start: ${missing.joinToString()}")
            permissionLauncher.launch(missing.toTypedArray())
            return
        }

        val useDashboard = binding.cbDashboardMode.isChecked
        if (useDashboard) {
            BridgeLog.i("UI", "Starting bridge in Car Dashboard Presentation mode (1152x432)")
            launchBridgeService(
                resultCode = Activity.RESULT_CANCELED,
                projectionData = null,
                useDashboard = true
            )
        } else {
            BridgeLog.i("UI", "Requesting MediaProjection consent for 1152x432 VirtualDisplay...")
            val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjectionLauncher.launch(mpManager.createScreenCaptureIntent())
        }
    }

    private fun launchBridgeService(
        resultCode: Int,
        projectionData: Intent?,
        useDashboard: Boolean,
        localSelfTest: Boolean = false,
        useMfiEncryption: Boolean = false,
        useZeroKeyAes: Boolean = true,
        configFlags: Int? = null,
        frameFlags: Int = 0x00,
        delayVideoSec: Int = 0,
        framingMode: String? = null,
        useZeroTs: Boolean = false
    ) {
        val intent = Intent(this, BridgeForegroundService::class.java).apply {
            action = BridgeForegroundService.ACTION_START
            putExtra(BridgeForegroundService.EXTRA_PROJECTION_RESULT_CODE, resultCode)
            if (projectionData != null) {
                putExtra(BridgeForegroundService.EXTRA_PROJECTION_DATA, projectionData)
            }
            putExtra(BridgeForegroundService.EXTRA_USE_DASHBOARD, useDashboard)
            putExtra(BridgeForegroundService.EXTRA_USE_AIRPLAY_FRAMING, binding.cbAirPlayFraming.isChecked)
            putExtra(BridgeForegroundService.EXTRA_USE_MFI_ENCRYPTION, useMfiEncryption)
            putExtra(BridgeForegroundService.EXTRA_USE_ZERO_KEY_AES, useZeroKeyAes)
            if (configFlags != null) putExtra(BridgeForegroundService.EXTRA_CONFIG_FLAGS, configFlags)
            putExtra(BridgeForegroundService.EXTRA_FRAME_FLAGS, frameFlags)
            putExtra(BridgeForegroundService.EXTRA_DELAY_VIDEO_SEC, delayVideoSec)
            if (framingMode != null) putExtra(BridgeForegroundService.EXTRA_FRAMING_MODE, framingMode)
            putExtra(BridgeForegroundService.EXTRA_USE_ZERO_TS, useZeroTs)
            putExtra(BridgeForegroundService.EXTRA_LOCAL_SELFTEST, localSelfTest)
            putExtra(BridgeForegroundService.EXTRA_SKIP_BT_IAP2, binding.cbSkipBt.isChecked)
            putExtra(BridgeForegroundService.EXTRA_IAP2_SERVER_ONLY, binding.cbIap2ServerMode.isChecked)
            putExtra(BridgeForegroundService.EXTRA_SSID_OVERRIDE, binding.etSsidOverride.text?.toString().orEmpty())
            putExtra(BridgeForegroundService.EXTRA_PASS_OVERRIDE, binding.etPassOverride.text?.toString().orEmpty())
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopBridgeService() {
        val intent = Intent(this, BridgeForegroundService::class.java).apply {
            action = BridgeForegroundService.ACTION_STOP
        }
        startService(intent)
    }

    private fun observeTelemetry() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    BridgeStateBus.status.collect { status ->
                        renderStatus(status)
                    }
                }
                launch {
                    BridgeLog.logs.collect { lines ->
                        binding.tvLogConsole.text = lines.joinToString("\n")
                        binding.scrollLog.post {
                            binding.scrollLog.fullScroll(View.FOCUS_DOWN)
                        }
                    }
                }
                launch {
                    TouchEventBridge.serviceActive.collect { active ->
                        binding.tvTouchStatus.text = if (active) "Touch: ACTIVE" else "Touch: OFF"
                        binding.tvTouchStatus.setTextColor(
                            ContextCompat.getColor(
                                this@MainActivity,
                                if (active) R.color.accent_green else R.color.text_secondary
                            )
                        )
                    }
                }
            }
        }
    }

    private fun renderStatus(status: BridgeStatus) {
        binding.btnToggleBridge.text = if (status.isRunning) {
            getString(R.string.btn_stop_bridge)
        } else {
            getString(R.string.btn_start_bridge)
        }

        val metricsSuffix = if (status.stage == BridgeStage.STREAMING) {
            " • %.1f fps • %d kbps".format(status.fps, status.bitrateKbps)
        } else {
            ""
        }
        binding.tvStateDetail.text = "State: ${status.stage.name} — ${status.detail}$metricsSuffix"
        binding.tvStateDetail.setTextColor(
            ContextCompat.getColor(
                this,
                when (status.stage) {
                    BridgeStage.ERROR -> R.color.accent_red
                    BridgeStage.STREAMING -> R.color.accent_green
                    BridgeStage.IDLE -> R.color.text_secondary
                    else -> R.color.accent_blue
                }
            )
        )

        val stageOrder = when (status.stage) {
            BridgeStage.IDLE -> 0
            BridgeStage.CONNECTING_BT -> 1
            BridgeStage.BT_READY -> 2
            BridgeStage.CONNECTING_WIFI -> 3
            BridgeStage.WIFI_BOUND -> 4
            BridgeStage.CONNECTING_RTSP -> 5
            BridgeStage.RTSP_READY -> 6
            BridgeStage.STREAMING -> 7
            BridgeStage.ERROR -> -1
        }

        applyChipColor(binding.chipBt, activeAt = 1, doneAt = 2, stageOrder = stageOrder)
        applyChipColor(binding.chipWifi, activeAt = 3, doneAt = 4, stageOrder = stageOrder)
        applyChipColor(binding.chipRtsp, activeAt = 5, doneAt = 6, stageOrder = stageOrder)
        applyChipColor(binding.chipStream, activeAt = 7, doneAt = 7, stageOrder = stageOrder)
    }

    private fun applyChipColor(chip: TextView, activeAt: Int, doneAt: Int, stageOrder: Int) {
        val colorRes = when {
            stageOrder == -1 -> R.color.accent_red
            stageOrder >= doneAt -> R.color.accent_green
            stageOrder == activeAt -> R.color.accent_amber
            else -> R.color.text_secondary
        }
        chip.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    private fun requiredRuntimePermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
        }
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun missingRuntimePermissions(): List<String> {
        return requiredRuntimePermissions().filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestMissingPermissions() {
        val missing = missingRuntimePermissions()
        if (missing.isEmpty()) {
            Toast.makeText(this, "All required permissions are already granted", Toast.LENGTH_SHORT).show()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun updatePermissionButtonState() {
        val missingCount = missingRuntimePermissions().size
        binding.btnPermissions.text = if (missingCount == 0) {
            "Perms OK"
        } else {
            "Grant ($missingCount)"
        }
    }
}
