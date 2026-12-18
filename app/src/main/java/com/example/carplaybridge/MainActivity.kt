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
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.carplaybridge.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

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
        val useDashboard = binding.cbDashboardMode.isChecked
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            BridgeLog.i("UI", "MediaProjection consent granted (useDashboard=$useDashboard -> audio capture enabled); starting BridgeForegroundService")
            launchBridgeService(
                resultCode = result.resultCode,
                projectionData = result.data,
                useDashboard = useDashboard
            )
        } else if (useDashboard) {
            BridgeLog.w("UI", "MediaProjection declined in Dashboard mode; starting dashboard without system audio capture")
            Toast.makeText(this, "Starting Dashboard (allow screen capture to route phone audio to 7090P)", Toast.LENGTH_LONG).show()
            launchBridgeService(
                resultCode = Activity.RESULT_CANCELED,
                projectionData = null,
                useDashboard = true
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
        if (launchIntent.getBooleanExtra("stop_bridge", false)) {
            BridgeLog.i("UI", "stop_bridge active -> stopping BridgeForegroundService cleanly (TEARDOWN)")
            stopBridgeService()
            return
        }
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
        val enableAudio = launchIntent.getBooleanExtra("enable_audio", true)
        val audioCipher = launchIntent.getStringExtra("audio_cipher") ?: "none"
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
                enableAudio = enableAudio,
                audioCipher = audioCipher,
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

        // Phone-to-7090P live address search & navigation controls
        binding.btnNavSearch.setOnClickListener {
            performPhoneMapSearch()
        }
        binding.btnNavYouTube.setOnClickListener {
            val q = binding.etNavSearch.text?.toString()?.trim().orEmpty()
            val url = if (q.isNotEmpty()) {
                "https://m.youtube.com/results?search_query=${java.net.URLEncoder.encode(q, "UTF-8")}"
            } else {
                "https://m.youtube.com"
            }
            CarNavigationBus.sendCommand(NavCommand.OpenYouTube(url, if (q.isNotEmpty()) "YT: $q" else "YouTube"))
            Toast.makeText(this, "Opened YouTube on 7090P", Toast.LENGTH_SHORT).show()
        }
        binding.btnNavYtMusic.setOnClickListener {
            val q = binding.etNavSearch.text?.toString()?.trim().orEmpty()
            val url = if (q.isNotEmpty()) {
                "https://music.youtube.com/search?q=${java.net.URLEncoder.encode(q, "UTF-8")}"
            } else {
                "https://music.youtube.com"
            }
            CarNavigationBus.sendCommand(NavCommand.OpenYouTube(url, if (q.isNotEmpty()) "YTM: $q" else "YT Music"))
            Toast.makeText(this, "Opened YT Music on 7090P", Toast.LENGTH_SHORT).show()
        }
        binding.etNavSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                performPhoneMapSearch()
                true
            } else {
                false
            }
        }
        binding.btnNavStyle.setOnClickListener {
            val next = CarNavigationBus.mapStyle.value.next()
            CarNavigationBus.sendCommand(NavCommand.SetStyle(next))
        }
        binding.btnNavRecenter.setOnClickListener {
            CarNavigationBus.sendCommand(NavCommand.Recenter)
        }
        binding.btnNavClear.setOnClickListener {
            CarNavigationBus.sendCommand(NavCommand.ClearRoute)
            binding.navResultsContainer.visibility = View.GONE
            binding.navResultsContainer.removeAllViews()
        }
    }

    private fun performPhoneMapSearch() {
        val query = binding.etNavSearch.text?.toString()?.trim().orEmpty()
        if (query.isEmpty()) return
        // Hide soft keyboard so results are immediately visible
        runCatching {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(binding.etNavSearch.windowToken, 0)
        }
        binding.navResultsContainer.visibility = View.VISIBLE
        binding.navResultsContainer.removeAllViews()
        binding.navResultsContainer.addView(
            TextView(this).apply {
                text = "Searching \"$query\"..."
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_blue))
                textSize = 12f
                setPadding(6, 6, 6, 6)
            }
        )
        lifecycleScope.launch {
            val results = withContext(Dispatchers.IO) {
                CarNavigationBus.searchPlaces(query, limit = 4)
            }
            binding.navResultsContainer.removeAllViews()
            if (results.isEmpty()) {
                binding.navResultsContainer.addView(
                    TextView(this@MainActivity).apply {
                        text = "No places found for \"$query\""
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_red))
                        textSize = 12f
                        setPadding(6, 6, 6, 6)
                    }
                )
                return@launch
            }
            for (place in results) {
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_pill_btn)
                    setPadding(12, 8, 8, 8)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = 6 }
                }
                val dist = place.distanceKm?.let { String.format(Locale.US, " • %.1f km", it) }.orEmpty()
                val infoCol = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    addView(TextView(this@MainActivity).apply {
                        text = "${place.name}$dist"
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                        textSize = 13f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                        maxLines = 1
                    })
                    addView(TextView(this@MainActivity).apply {
                        text = place.subtitle
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                        textSize = 11f
                        maxLines = 1
                    })
                }
                val btnPin = TextView(this@MainActivity).apply {
                    text = "Show"
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_blue))
                    textSize = 12f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setPadding(12, 10, 12, 10)
                    isClickable = true
                    setOnClickListener {
                        CarNavigationBus.sendCommand(NavCommand.PreviewPlace(place.lat, place.lon, place.name))
                        Toast.makeText(this@MainActivity, "Showing ${place.name} on 7090P", Toast.LENGTH_SHORT).show()
                    }
                }
                val btnGo = TextView(this@MainActivity).apply {
                    text = "Route →"
                    setTextColor(0xFFFFFFFF.toInt())
                    textSize = 12f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setBackgroundResource(R.drawable.bg_green_btn)
                    setPadding(16, 10, 16, 10)
                    isClickable = true
                    setOnClickListener {
                        CarNavigationBus.sendCommand(NavCommand.RouteTo(place.lat, place.lon, place.name))
                        binding.navResultsContainer.visibility = View.GONE
                        Toast.makeText(this@MainActivity, "Routing to ${place.name} on 7090P", Toast.LENGTH_SHORT).show()
                    }
                }
                row.setOnClickListener {
                    CarNavigationBus.sendCommand(NavCommand.RouteTo(place.lat, place.lon, place.name))
                    binding.navResultsContainer.visibility = View.GONE
                    Toast.makeText(this@MainActivity, "Routing to ${place.name} on 7090P", Toast.LENGTH_SHORT).show()
                }
                row.addView(infoCol)
                row.addView(btnPin)
                row.addView(btnGo)
                binding.navResultsContainer.addView(row)
            }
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
        BridgeLog.i("UI", "Requesting MediaProjection consent (dashboard=$useDashboard, enables CarPlay Wi-Fi audio)...")
        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(mpManager.createScreenCaptureIntent())
    }

    private fun launchBridgeService(
        resultCode: Int,
        projectionData: Intent?,
        useDashboard: Boolean,
        localSelfTest: Boolean = false,
        useMfiEncryption: Boolean = false,
        enableAudio: Boolean = true,
        audioCipher: String = "none",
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
            putExtra(BridgeForegroundService.EXTRA_ENABLE_AUDIO, enableAudio)
            putExtra(BridgeForegroundService.EXTRA_AUDIO_CIPHER, audioCipher)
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
                launch {
                    CarNavigationBus.activeRoute.collect { route ->
                        if (route == null) {
                            binding.tvPhoneNavStatus.text = "7090P Map: ${CarNavigationBus.navStatusText.value}"
                        } else {
                            val step = route.steps.getOrNull(route.currentStepIndex)
                            binding.tvPhoneNavStatus.text = "${step?.arrow ?: "↱"} ${step?.instruction ?: route.destinationName} (${route.totalDurationMin}m • ETA ${route.etaText})"
                        }
                    }
                }
                launch {
                    while (true) {
                        val st = AudioRouteHelper.current(this@MainActivity)
                        binding.tvAudioRoute.text = st.label
                        binding.tvAudioRoute.setTextColor(
                            ContextCompat.getColor(
                                this@MainActivity,
                                when (st.route) {
                                    AudioRouteHelper.Route.HEAD_UNIT_BT -> R.color.accent_green
                                    AudioRouteHelper.Route.OTHER_BT -> R.color.accent_amber
                                    AudioRouteHelper.Route.PHONE -> R.color.accent_red
                                }
                            )
                        )
                        kotlinx.coroutines.delay(2_000L)
                    }
                }
                launch {
                    CarNavigationBus.mapStyle.collect { style ->
                        binding.btnNavStyle.text = style.label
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
        add(Manifest.permission.RECORD_AUDIO)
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
