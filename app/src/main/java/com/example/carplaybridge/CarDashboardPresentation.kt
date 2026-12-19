package com.example.carplaybridge

import android.Manifest
import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Functional 1152x432 CarPlay-style automotive dashboard rendered onto the 7090P VirtualDisplay.
 * Features:
 * - Native zero-API-key OpenStreetMap / Esri Satellite map with Dark / Day / Satellite modes
 * - Live OSRM Turn-by-Turn directions banner + on-screen 7090P search & keyboard
 * - Real-time Phone-to-HeadUnit address search & routing via CarNavigationBus
 * - Direct native MotionEvent touch injection from 7090P HID reports
 * - System media controls (Spotify, YouTube Music, etc.) + built-in live Car Radio streamer
 * - Touch phone dialer & quick app launchers
 */
class CarDashboardPresentation(
    outerContext: Context,
    display: Display
) : Presentation(outerContext, display) {

    private enum class DashboardTab {
        HOME, MAP, YOUTUBE, MUSIC, PHONE
    }

    private val handler = Handler(Looper.getMainLooper())
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val audioManager = outerContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val locationManager = outerContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private var rootView: View? = null
    private var touchOverlay: TouchOverlayView? = null
    private var carMapView: CarMapView? = null

    private var tvClock: TextView? = null
    private var tvSpeed: TextView? = null
    private var tvStatus: TextView? = null
    private var tvMapStatus: TextView? = null
    private var btnMapStyleCycle: TextView? = null

    // Live Turn-by-Turn banner views
    private var cardTurnBanner: View? = null
    private var tvTurnArrow: TextView? = null
    private var tvTurnInstruction: TextView? = null
    private var tvTurnSub: TextView? = null

    // On-screen 7090P search overlay views
    private var overlayMapSearch: View? = null
    private var tvCarSearchQuery: TextView? = null
    private var carSearchResultsContainer: LinearLayout? = null
    private var carKeyboardContainer: LinearLayout? = null
    private val carSearchText = StringBuilder()

    private var btnDockHome: TextView? = null
    private var btnDockMap: TextView? = null
    private var btnDockYouTube: TextView? = null
    private var btnDockMusic: TextView? = null
    private var btnDockPhone: TextView? = null

    private var stageMapSplit: View? = null
    private var colHomeRight: View? = null
    private var stageYouTubeFull: View? = null
    private var stageMusicFull: View? = null
    private var stagePhoneFull: View? = null

    // Embedded YouTube / YT Music WebView
    private var ytWebContainer: FrameLayout? = null
    private var ytWebView: WebView? = null
    private var tvYtStatus: TextView? = null
    private var btnYtModeVideo: TextView? = null
    private var btnYtModeMusic: TextView? = null
    private var ytCurrentIsMusic: Boolean = false

    private var tvMiniMusicState: TextView? = null
    private var tvMiniVolume: TextView? = null
    private var tvMiniSourceBadge: TextView? = null
    private var tvMiniTrackTitle: TextView? = null
    private var tvMiniTrackSub: TextView? = null
    private var progressMiniMedia: ProgressBar? = null
    private var btnMiniPlayPause: TextView? = null
    private var btnMiniSpotify: TextView? = null
    private var btnMiniYtMusic: TextView? = null
    private var btnMiniYouTube: TextView? = null
    private var btnMiniRadio: TextView? = null
    private var tvFullMusicBadge: TextView? = null
    private var tvFullMusicTitle: TextView? = null
    private var tvFullMusicSub: TextView? = null

    private var lastMediaSource: String = "MEDIA"
    private var ytLiveTitle: String? = null
    private var ytLivePlaying: Boolean = false
    private var ytLivePosSec: Int = 0
    private var ytLiveDurSec: Int = 0

    private var tvDialNumber: TextView? = null
    private val dialedNumber = StringBuilder()

    private var activeTab: DashboardTab = DashboardTab.HOME
    private var frameCounter: Int = 0
    private var touchDownTimeMs: Long = 0L

    // Built-in live radio player (SomaFM reliable HTTPS MP3 streams)
    private var radioPlayer: MediaPlayer? = null
    private var activeRadioStation: String? = null
    private var isRadioPlaying: Boolean = false

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            applyLocation(location)
        }
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private val framePump = object : Runnable {
        override fun run() {
            frameCounter++
            rootView?.invalidate()
            if (frameCounter % 25 == 0) {
                tvClock?.text = timeFormat.format(Date())
                val status = BridgeStateBus.status.value
                tvStatus?.text = String.format(Locale.US, "%.0f fps", status.fps)
                pollWebViewMediaState()
                updateMusicUiState()
            }
            handler.postDelayed(this, 36L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.presentation_car_dashboard)

        rootView = window?.decorView
        touchOverlay = findViewById(R.id.touchOverlay)
        carMapView = findViewById(R.id.carMapView)

        tvClock = findViewById(R.id.tvDashClock)
        tvSpeed = findViewById(R.id.tvDashSpeed)
        tvStatus = findViewById(R.id.tvDashStatus)
        tvMapStatus = findViewById(R.id.tvMapStatus)
        btnMapStyleCycle = findViewById(R.id.btnMapStyleCycle)

        cardTurnBanner = findViewById(R.id.cardTurnBanner)
        tvTurnArrow = findViewById(R.id.tvTurnArrow)
        tvTurnInstruction = findViewById(R.id.tvTurnInstruction)
        tvTurnSub = findViewById(R.id.tvTurnSub)

        overlayMapSearch = findViewById(R.id.overlayMapSearch)
        tvCarSearchQuery = findViewById(R.id.tvCarSearchQuery)
        carSearchResultsContainer = findViewById(R.id.carSearchResultsContainer)
        carKeyboardContainer = findViewById(R.id.carKeyboardContainer)

        btnDockHome = findViewById(R.id.btnDockHome)
        btnDockMap = findViewById(R.id.btnDockMap)
        btnDockYouTube = findViewById(R.id.btnDockYouTube)
        btnDockMusic = findViewById(R.id.btnDockMusic)
        btnDockPhone = findViewById(R.id.btnDockPhone)

        stageMapSplit = findViewById(R.id.stageMapSplit)
        colHomeRight = findViewById(R.id.colHomeRight)
        stageYouTubeFull = findViewById(R.id.stageYouTubeFull)
        stageMusicFull = findViewById(R.id.stageMusicFull)
        stagePhoneFull = findViewById(R.id.stagePhoneFull)

        ytWebContainer = findViewById(R.id.ytWebContainer)
        tvYtStatus = findViewById(R.id.tvYtStatus)
        btnYtModeVideo = findViewById(R.id.btnYtModeVideo)
        btnYtModeMusic = findViewById(R.id.btnYtModeMusic)

        tvMiniMusicState = findViewById(R.id.tvMiniMusicState)
        tvMiniVolume = findViewById(R.id.tvMiniVolume)
        tvMiniSourceBadge = findViewById(R.id.tvMiniSourceBadge)
        tvMiniTrackTitle = findViewById(R.id.tvMiniTrackTitle)
        tvMiniTrackSub = findViewById(R.id.tvMiniTrackSub)
        progressMiniMedia = findViewById(R.id.progressMiniMedia)
        btnMiniPlayPause = findViewById(R.id.btnMiniPlayPause)
        btnMiniSpotify = findViewById(R.id.btnMiniSpotify)
        btnMiniYtMusic = findViewById(R.id.btnMiniYtMusic)
        btnMiniYouTube = findViewById(R.id.btnMiniYouTube)
        btnMiniRadio = findViewById(R.id.btnMiniRadio)
        tvFullMusicBadge = findViewById(R.id.tvFullMusicBadge)
        tvFullMusicTitle = findViewById(R.id.tvFullMusicTitle)
        tvFullMusicSub = findViewById(R.id.tvFullMusicSub)

        tvDialNumber = findViewById(R.id.tvDialNumber)
        tvClock?.text = timeFormat.format(Date())

        setupDockNavigation()
        setupMapControls()
        setupOnScreenSearch()
        setupYouTubeControls()
        setupMusicControls()
        setupPhoneDialer()
        selectTab(DashboardTab.HOME)
        updateMusicUiState()
    }

    override fun onStart() {
        super.onStart()
        TouchEventBridge.setDashboardTouchHandler { ev -> injectDirectTouch(ev) }
        observeNavigationBus()
        startGpsTracking()
        handler.post(framePump)
    }

    override fun onStop() {
        TouchEventBridge.setDashboardTouchHandler(null)
        uiScope.cancel()
        stopGpsTracking()
        stopRadio()
        runCatching {
            ytWebView?.stopLoading()
            ytWebView?.destroy()
        }
        ytWebView = null
        carMapView?.shutdown()
        handler.removeCallbacks(framePump)
        super.onStop()
    }

    private fun observeNavigationBus() {
        // React instantaneously to address searches & commands sent from MainActivity (phone)
        uiScope.launch {
            CarNavigationBus.commands.collect { cmd ->
                when (cmd) {
                    is NavCommand.RouteTo -> {
                        if (activeTab != DashboardTab.HOME && activeTab != DashboardTab.MAP) {
                            selectTab(DashboardTab.HOME)
                        }
                        overlayMapSearch?.visibility = View.GONE
                        carMapView?.routeToPoint(cmd.lat, cmd.lon, cmd.name)
                    }
                    is NavCommand.PreviewPlace -> {
                        if (activeTab != DashboardTab.HOME && activeTab != DashboardTab.MAP) {
                            selectTab(DashboardTab.HOME)
                        }
                        overlayMapSearch?.visibility = View.GONE
                        carMapView?.previewLocation(cmd.lat, cmd.lon, cmd.name)
                    }
                    is NavCommand.OpenYouTube -> {
                        openYouTubeUrl(cmd.url, isMusic = cmd.url.contains("music.youtube"), label = cmd.label)
                    }
                    NavCommand.ClearRoute -> {
                        carMapView?.clearRoute()
                        renderTurnBanner(null)
                    }
                    NavCommand.Recenter -> {
                        carMapView?.recenterOnGps()
                    }
                    is NavCommand.SetStyle -> {
                        carMapView?.setTileStyle(cmd.style)
                        btnMapStyleCycle?.text = cmd.style.label
                    }
                }
            }
        }
        // Keep the Turn-by-Turn banner synced as live GPS advances maneuvers
        uiScope.launch {
            CarNavigationBus.activeRoute.collect { route ->
                carMapView?.syncRouteFromBus(route)
                renderTurnBanner(route)
            }
        }
    }

    private fun renderTurnBanner(route: ActiveRoute?) {
        if (route == null) {
            cardTurnBanner?.visibility = View.GONE
            tvMapStatus?.visibility = View.VISIBLE
            return
        }
        cardTurnBanner?.visibility = View.VISIBLE
        tvMapStatus?.visibility = View.GONE

        val step = route.steps.getOrNull(route.currentStepIndex)
        tvTurnArrow?.text = step?.arrow ?: "↑"
        tvTurnInstruction?.text = step?.instruction ?: "Navigate to ${route.destinationName}"
        val stepDistText = CarNavigationBus.formatDistance(
            route.distanceToNextStepM.takeIf { it > 0.0 } ?: (step?.distanceM ?: (route.totalDistanceKm * 1000.0))
        )
        tvTurnSub?.text = String.format(
            Locale.US,
            "in %s  •  %.1f km  •  %d min  •  ETA %s",
            stepDistText,
            route.totalDistanceKm,
            route.totalDurationMin,
            route.etaText
        )
    }

    /**
     * Dispatches incoming 7090P CarPlay HID touch events directly into this Presentation's
     * Android view hierarchy as native MotionEvents on the Main Looper.
     */
    private fun injectDirectTouch(event: CarPlayTouchEvent): Boolean {
        val decor = window?.decorView ?: return false
        handler.post {
            val viewW = decor.width.takeIf { it > 0 } ?: VideoStreamEncoder.VIDEO_WIDTH
            val viewH = decor.height.takeIf { it > 0 } ?: VideoStreamEncoder.VIDEO_HEIGHT
            val x = ((event.x / event.sourceWidth.coerceAtLeast(1)) * viewW).coerceIn(0f, (viewW - 1).toFloat())
            val y = ((event.y / event.sourceHeight.coerceAtLeast(1)) * viewH).coerceIn(0f, (viewH - 1).toFloat())

            val now = SystemClock.uptimeMillis()
            val motionAction = when (event.action) {
                TouchAction.DOWN -> {
                    touchDownTimeMs = now
                    MotionEvent.ACTION_DOWN
                }
                TouchAction.MOVE -> MotionEvent.ACTION_MOVE
                TouchAction.UP -> MotionEvent.ACTION_UP
            }
            if (touchDownTimeMs == 0L) touchDownTimeMs = now

            touchOverlay?.showTouch(x, y, event.action != TouchAction.UP)

            val motionEvent = MotionEvent.obtain(
                touchDownTimeMs,
                now,
                motionAction,
                x,
                y,
                0
            )
            motionEvent.source = InputDevice.SOURCE_TOUCHSCREEN
            runCatching {
                decor.dispatchTouchEvent(motionEvent)
            }.onFailure {
                BridgeLog.w("Dashboard", "Direct touch dispatch error: ${it.message}")
            }
            motionEvent.recycle()
        }
        return true
    }

    private fun setupDockNavigation() {
        btnDockHome?.setOnClickListener { selectTab(DashboardTab.HOME) }
        btnDockMap?.setOnClickListener { selectTab(DashboardTab.MAP) }
        btnDockYouTube?.setOnClickListener {
            selectTab(DashboardTab.YOUTUBE)
            ensureYouTubeWebViewLoaded()
        }
        btnDockMusic?.setOnClickListener { selectTab(DashboardTab.MUSIC) }
        btnDockPhone?.setOnClickListener { selectTab(DashboardTab.PHONE) }
    }

    private fun selectTab(tab: DashboardTab) {
        activeTab = tab
        styleDockButton(btnDockHome, tab == DashboardTab.HOME)
        styleDockButton(btnDockMap, tab == DashboardTab.MAP)
        styleDockButton(btnDockYouTube, tab == DashboardTab.YOUTUBE, inactiveColor = 0xFFF87171.toInt())
        styleDockButton(btnDockMusic, tab == DashboardTab.MUSIC)
        styleDockButton(btnDockPhone, tab == DashboardTab.PHONE)

        when (tab) {
            DashboardTab.HOME -> {
                stageMapSplit?.visibility = View.VISIBLE
                colHomeRight?.visibility = View.VISIBLE
                stageYouTubeFull?.visibility = View.GONE
                stageMusicFull?.visibility = View.GONE
                stagePhoneFull?.visibility = View.GONE
            }
            DashboardTab.MAP -> {
                stageMapSplit?.visibility = View.VISIBLE
                colHomeRight?.visibility = View.GONE
                stageYouTubeFull?.visibility = View.GONE
                stageMusicFull?.visibility = View.GONE
                stagePhoneFull?.visibility = View.GONE
            }
            DashboardTab.YOUTUBE -> {
                stageMapSplit?.visibility = View.GONE
                stageYouTubeFull?.visibility = View.VISIBLE
                stageMusicFull?.visibility = View.GONE
                stagePhoneFull?.visibility = View.GONE
            }
            DashboardTab.MUSIC -> {
                stageMapSplit?.visibility = View.GONE
                stageYouTubeFull?.visibility = View.GONE
                stageMusicFull?.visibility = View.VISIBLE
                stagePhoneFull?.visibility = View.GONE
            }
            DashboardTab.PHONE -> {
                stageMapSplit?.visibility = View.GONE
                stageYouTubeFull?.visibility = View.GONE
                stageMusicFull?.visibility = View.GONE
                stagePhoneFull?.visibility = View.VISIBLE
            }
        }
        BridgeLog.i("Dashboard", "Switched CarPlay tab -> ${tab.name}")
    }

    private fun styleDockButton(btn: TextView?, active: Boolean, inactiveColor: Int = 0xFFCBD5E1.toInt()) {
        btn ?: return
        btn.setBackgroundResource(if (active) R.drawable.bg_dock_btn_active else R.drawable.bg_pill_btn)
        btn.setTextColor(if (active) 0xFFFFFFFF.toInt() else inactiveColor)
    }

    private fun setupYouTubeControls() {
        btnYtModeVideo?.setOnClickListener {
            openYouTubeUrl("https://m.youtube.com", isMusic = false, label = "YouTube")
        }
        btnYtModeMusic?.setOnClickListener {
            openYouTubeUrl("https://music.youtube.com", isMusic = true, label = "YT Music")
        }
        findViewById<View>(R.id.btnYtBack)?.setOnClickListener {
            if (ytWebView?.canGoBack() == true) ytWebView?.goBack()
        }
        findViewById<View>(R.id.btnYtReload)?.setOnClickListener {
            ytWebView?.reload()
        }
        findViewById<View>(R.id.btnYtPlayPause)?.setOnClickListener {
            ytWebView?.evaluateJavascript(
                "(function(){var v=document.querySelector('video,audio');if(v){if(v.paused)v.play();else v.pause();}})();",
                null
            )
        }
        findViewById<View>(R.id.btnYtPresetLofi)?.setOnClickListener {
            openYouTubeUrl("https://m.youtube.com/results?search_query=lofi+hip+hop+radio+beats+to+drive+to", isMusic = false, label = "Lo-Fi Radio")
        }
        findViewById<View>(R.id.btnYtPresetDrive)?.setOnClickListener {
            openYouTubeUrl("https://m.youtube.com/results?search_query=night+drive+music+mix", isMusic = false, label = "Drive Mix")
        }
    }

    private fun openYouTubeUrl(url: String, isMusic: Boolean, label: String) {
        stopRadio()
        ytCurrentIsMusic = isMusic
        lastMediaSource = if (isMusic) "YTMUSIC" else "YOUTUBE"
        selectTab(DashboardTab.YOUTUBE)
        btnYtModeVideo?.setBackgroundResource(if (!isMusic) R.drawable.bg_dock_btn_active else R.drawable.bg_pill_btn)
        btnYtModeMusic?.setBackgroundResource(if (isMusic) R.drawable.bg_dock_btn_active else R.drawable.bg_pill_btn)
        btnYtModeMusic?.setTextColor(if (isMusic) 0xFFFFFFFF.toInt() else 0xFFF87171.toInt())
        tvYtStatus?.text = "Loading $label..."
        val wv = ensureYouTubeWebViewLoaded()
        wv?.loadUrl(url)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureYouTubeWebViewLoaded(): WebView? {
        ytWebView?.let { return it }
        val container = ytWebContainer ?: return null
        return runCatching {
            val wv = WebView(context).apply {
                setLayerType(View.LAYER_TYPE_HARDWARE, null)
                setBackgroundColor(0xFF000000.toInt())
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    userAgentString =
                        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
                }
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                webChromeClient = WebChromeClient()
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val u = request?.url?.toString().orEmpty()
                        // Keep YouTube / Google sign-in links inside the embedded 7090P player
                        return !(u.startsWith("http://") || u.startsWith("https://"))
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        tvYtStatus?.text = view?.title?.take(34) ?: (if (ytCurrentIsMusic) "YT Music" else "YouTube")
                        // Dismiss annoying "Open in YouTube App" banners
                        view?.evaluateJavascript(
                            "(function(){var s=document.createElement('style');s.innerHTML='.ytm-autonav-bar,ytm-app-install-banner,ytmusic-mealbar-promo-renderer{display:none!important;}';document.head.appendChild(s);})();",
                            null
                        )
                    }
                }
            }
            container.removeAllViews()
            container.addView(
                wv,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            ytWebView = wv
            wv.loadUrl("https://m.youtube.com")
            BridgeLog.i("Dashboard", "Embedded YouTube/YT Music WebView initialized on 7090P Presentation")
            wv
        }.onFailure { e ->
            BridgeLog.e("Dashboard", "Failed to initialize YouTube WebView", e)
            tvYtStatus?.text = "WebView error: ${e.message}"
        }.getOrNull()
    }

    private fun setupMapControls() {
        carMapView?.onStatusChanged = { text ->
            tvMapStatus?.text = text
        }
        carMapView?.onRouteChanged = { route ->
            renderTurnBanner(route)
        }
        findViewById<View>(R.id.btnMapZoomIn)?.setOnClickListener { carMapView?.zoomIn() }
        findViewById<View>(R.id.btnMapZoomOut)?.setOnClickListener { carMapView?.zoomOut() }
        findViewById<View>(R.id.btnMapRecenter)?.setOnClickListener { carMapView?.recenterOnGps() }
        findViewById<View>(R.id.btnTurnNext)?.setOnClickListener { CarNavigationBus.advanceStepManually() }
        findViewById<View>(R.id.btnTurnEnd)?.setOnClickListener { carMapView?.clearRoute() }

        btnMapStyleCycle?.setOnClickListener {
            val nextStyle = (carMapView?.getTileStyle() ?: MapTileStyle.DARK).next()
            CarNavigationBus.sendCommand(NavCommand.SetStyle(nextStyle))
        }
        findViewById<View>(R.id.btnMapSearchOpen)?.setOnClickListener {
            if (activeTab == DashboardTab.HOME) {
                selectTab(DashboardTab.MAP)
            }
            overlayMapSearch?.visibility = View.VISIBLE
            renderCarSearchQuickSuggestions()
        }
        findViewById<View>(R.id.btnPoiGas)?.setOnClickListener {
            carMapView?.routeToNearbyQuery("Gas", "fuel")
        }
        findViewById<View>(R.id.btnPoiCoffee)?.setOnClickListener {
            carMapView?.routeToNearbyQuery("Coffee", "cafe")
        }
        findViewById<View>(R.id.btnPoiFood)?.setOnClickListener {
            carMapView?.routeToNearbyQuery("Food", "restaurant")
        }
        findViewById<View>(R.id.btnPoiParking)?.setOnClickListener {
            carMapView?.routeToNearbyQuery("Parking", "parking")
        }
        findViewById<View>(R.id.btnMapClearRoute)?.setOnClickListener {
            carMapView?.clearRoute()
        }
    }

    private fun setupOnScreenSearch() {
        findViewById<View>(R.id.btnCarSearchClose)?.setOnClickListener {
            overlayMapSearch?.visibility = View.GONE
        }
        findViewById<View>(R.id.btnCarSearchBack)?.setOnClickListener {
            if (carSearchText.isNotEmpty()) {
                carSearchText.deleteCharAt(carSearchText.length - 1)
                tvCarSearchQuery?.text = carSearchText.toString()
            }
        }
        findViewById<View>(R.id.btnCarSearchGo)?.setOnClickListener {
            runOnScreenSearch(carSearchText.toString())
        }

        // Build compact 3-row QWERTY touch keyboard for 7090P
        val container = carKeyboardContainer ?: return
        container.removeAllViews()
        val rows = listOf(
            listOf("Q", "W", "E", "R", "T", "Y", "U", "I", "O", "P"),
            listOf("A", "S", "D", "F", "G", "H", "J", "K", "L"),
            listOf("Z", "X", "C", "V", "B", "N", "M", "SPACE", "CLR")
        )
        for (rowKeys in rows) {
            val rowLayout = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    44
                ).apply { topMargin = 4 }
            }
            for (k in rowKeys) {
                val weight = if (k == "SPACE") 2.2f else if (k == "CLR") 1.3f else 1f
                val btn = TextView(context).apply {
                    text = if (k == "SPACE") "SPACE" else k
                    gravity = Gravity.CENTER
                    setTextColor(if (k == "CLR") 0xFFFCA5A5.toInt() else 0xFFFFFFFF.toInt())
                    textSize = if (k.length > 1) 12f else 15f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setBackgroundResource(R.drawable.bg_pill_btn)
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        weight
                    ).apply { marginEnd = 4 }
                    setOnClickListener {
                        when (k) {
                            "SPACE" -> if (carSearchText.length < 36) carSearchText.append(' ')
                            "CLR" -> carSearchText.clear()
                            else -> if (carSearchText.length < 36) carSearchText.append(k.lowercase())
                        }
                        tvCarSearchQuery?.text = carSearchText.toString()
                    }
                }
                rowLayout.addView(btn)
            }
            container.addView(rowLayout)
        }
    }

    private fun renderCarSearchQuickSuggestions() {
        val list = carSearchResultsContainer ?: return
        list.removeAllViews()
        val chipsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                44
            ).apply { bottomMargin = 6 }
        }
        val categories = listOf(
            "Gas" to "fuel",
            "Coffee" to "cafe",
            "Food" to "restaurant",
            "Market" to "supermarket",
            "Pharmacy" to "pharmacy",
            "Hospital" to "hospital"
        )
        for ((label, query) in categories) {
            val chip = TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(0xFF38BDF8.toInt())
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setBackgroundResource(R.drawable.bg_pill_btn)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    1f
                ).apply { marginEnd = 6 }
                setOnClickListener {
                    carSearchText.clear()
                    carSearchText.append(query)
                    tvCarSearchQuery?.text = label
                    runOnScreenSearch(query)
                }
            }
            chipsRow.addView(chip)
        }
        list.addView(chipsRow)

        val hint = TextView(context).apply {
            text = "Tip: You can also type any address on your phone in CarPlayBridge — it routes here instantly!"
            setTextColor(0xFF94A3B8.toInt())
            textSize = 14f
            setPadding(8, 12, 8, 8)
        }
        list.addView(hint)
    }

    private fun runOnScreenSearch(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        val list = carSearchResultsContainer ?: return
        list.removeAllViews()
        list.addView(
            TextView(context).apply {
                text = "Searching \"$trimmed\"..."
                setTextColor(0xFF38BDF8.toInt())
                textSize = 16f
                setPadding(10, 14, 10, 10)
            }
        )
        uiScope.launch {
            val results = withContext(Dispatchers.IO) {
                CarNavigationBus.searchPlaces(trimmed, limit = 3)
            }
            list.removeAllViews()
            if (results.isEmpty()) {
                list.addView(
                    TextView(context).apply {
                        text = "No results found for \"$trimmed\""
                        setTextColor(0xFFFCA5A5.toInt())
                        textSize = 16f
                        setPadding(10, 14, 10, 10)
                    }
                )
                return@launch
            }
            for (place in results.take(3)) {
                val distStr = place.distanceKm?.let { String.format(Locale.US, " • %.1f km", it) }.orEmpty()
                val row = TextView(context).apply {
                    text = "↱  ${place.name}$distStr  —  ${place.subtitle}"
                    setTextColor(0xFFF8FAFC.toInt())
                    textSize = 15f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_pill_btn)
                    setPadding(14, 0, 14, 0)
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        46
                    ).apply { bottomMargin = 6 }
                    setOnClickListener {
                        overlayMapSearch?.visibility = View.GONE
                        carMapView?.routeToPoint(place.lat, place.lon, place.name)
                    }
                }
                list.addView(row)
            }
        }
    }

    private fun setupMusicControls() {
        val useWebViewControls = {
            ytWebView != null && (ytLivePlaying || (lastMediaSource == "YOUTUBE" || lastMediaSource == "YTMUSIC")) && !audioManager.isMusicActive
        }
        val playPauseAction = View.OnClickListener {
            when {
                radioPlayer != null -> toggleRadioPlayPause()
                useWebViewControls() || ytLivePlaying -> {
                    ytWebView?.evaluateJavascript(
                        "(function(){var v=document.querySelector('video');if(v){if(v.paused)v.play();else v.pause();}})()",
                        null
                    )
                }
                else -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            }
            handler.postDelayed({
                pollWebViewMediaState()
                updateMusicUiState()
            }, 220L)
        }
        val prevAction = View.OnClickListener {
            when {
                radioPlayer != null -> playRadioStation("Groove Salad • Chill", "https://ice2.somafm.com/groovesalad-128-mp3")
                useWebViewControls() || ytLivePlaying -> {
                    ytWebView?.evaluateJavascript(
                        "(function(){var b=document.querySelector('.ytp-prev-button,[aria-label*=\"Previous\"]');if(b)b.click();else{var v=document.querySelector('video');if(v)v.currentTime=0;}})()",
                        null
                    )
                }
                else -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            }
        }
        val nextAction = View.OnClickListener {
            when {
                radioPlayer != null -> playRadioStation("Beat Blender • House", "https://ice2.somafm.com/beatblender-128-mp3")
                useWebViewControls() || ytLivePlaying -> {
                    ytWebView?.evaluateJavascript(
                        "(function(){var b=document.querySelector('.ytp-next-button,[aria-label*=\"Next\"]');if(b)b.click();})()",
                        null
                    )
                }
                else -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
            }
        }
        val rewindAction = View.OnClickListener {
            if (useWebViewControls() || ytLivePlaying) {
                ytWebView?.evaluateJavascript(
                    "(function(){var v=document.querySelector('video');if(v)v.currentTime=Math.max(0,v.currentTime-10);})()",
                    null
                )
            } else {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_REWIND)
            }
        }
        val forwardAction = View.OnClickListener {
            if (useWebViewControls() || ytLivePlaying) {
                ytWebView?.evaluateJavascript(
                    "(function(){var v=document.querySelector('video');if(v)v.currentTime+=10;})()",
                    null
                )
            } else {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
            }
        }
        val volDownAction = View.OnClickListener {
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
            updateMusicUiState()
        }
        val volUpAction = View.OnClickListener {
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
            updateMusicUiState()
        }
        val spotifyAction = View.OnClickListener {
            stopRadio()
            lastMediaSource = "SPOTIFY"
            launchAppOrUri("com.spotify.music", Uri.parse("spotify:"))
            handler.postDelayed({
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
                updateMusicUiState()
            }, 1_200L)
        }
        val ytMusicAction = View.OnClickListener {
            lastMediaSource = "YTMUSIC"
            openYouTubeUrl("https://music.youtube.com", isMusic = true, label = "YT Music")
        }
        val ytVideoAction = View.OnClickListener {
            lastMediaSource = "YOUTUBE"
            openYouTubeUrl("https://m.youtube.com", isMusic = false, label = "YouTube")
        }
        val radioToggleAction = View.OnClickListener {
            lastMediaSource = "RADIO"
            if (isRadioPlaying) {
                stopRadio()
            } else {
                playRadioStation("Groove Salad • Ambient Chill", "https://ice2.somafm.com/groovesalad-128-mp3")
            }
        }

        findViewById<View>(R.id.btnMiniPlayPause)?.setOnClickListener(playPauseAction)
        findViewById<View>(R.id.btnMiniPrev)?.setOnClickListener(prevAction)
        findViewById<View>(R.id.btnMiniNext)?.setOnClickListener(nextAction)
        findViewById<View>(R.id.btnMiniRewind)?.setOnClickListener(rewindAction)
        findViewById<View>(R.id.btnMiniForward)?.setOnClickListener(forwardAction)
        findViewById<View>(R.id.btnMiniVolDown)?.setOnClickListener(volDownAction)
        findViewById<View>(R.id.btnMiniVolUp)?.setOnClickListener(volUpAction)
        findViewById<View>(R.id.btnMiniSpotify)?.setOnClickListener(spotifyAction)
        findViewById<View>(R.id.btnMiniYtMusic)?.setOnClickListener(ytMusicAction)
        findViewById<View>(R.id.btnMiniYouTube)?.setOnClickListener(ytVideoAction)
        findViewById<View>(R.id.btnMiniRadio)?.setOnClickListener(radioToggleAction)

        findViewById<View>(R.id.btnFullPlayPause)?.setOnClickListener(playPauseAction)
        findViewById<View>(R.id.btnFullPrev)?.setOnClickListener(prevAction)
        findViewById<View>(R.id.btnFullNext)?.setOnClickListener(nextAction)
        findViewById<View>(R.id.btnFullVolDown)?.setOnClickListener(volDownAction)
        findViewById<View>(R.id.btnFullVolUp)?.setOnClickListener(volUpAction)
        findViewById<View>(R.id.btnFullSpotify)?.setOnClickListener(spotifyAction)
        findViewById<View>(R.id.btnFullYtMusic)?.setOnClickListener(ytMusicAction)

        findViewById<View>(R.id.btnRadioChill)?.setOnClickListener {
            lastMediaSource = "RADIO"
            playRadioStation("Groove Salad • Ambient Chill", "https://ice2.somafm.com/groovesalad-128-mp3")
        }
        findViewById<View>(R.id.btnRadioBeats)?.setOnClickListener {
            lastMediaSource = "RADIO"
            playRadioStation("Beat Blender • Deep House", "https://ice2.somafm.com/beatblender-128-mp3")
        }
        findViewById<View>(R.id.btnRadioSynth)?.setOnClickListener {
            lastMediaSource = "RADIO"
            playRadioStation("Vaporwaves • Night Drive", "https://ice2.somafm.com/vaporwaves-128-mp3")
        }
        findViewById<View>(R.id.btnRadioStop)?.setOnClickListener {
            stopRadio()
        }
    }

    private fun setupPhoneDialer() {
        val digitBindings = listOf(
            R.id.key0 to "0", R.id.key1 to "1", R.id.key2 to "2", R.id.key3 to "3",
            R.id.key4 to "4", R.id.key5 to "5", R.id.key6 to "6", R.id.key7 to "7",
            R.id.key8 to "8", R.id.key9 to "9", R.id.keyStar to "*", R.id.keyHash to "#"
        )
        for ((id, ch) in digitBindings) {
            findViewById<View>(id)?.setOnClickListener {
                if (dialedNumber.length < 18) {
                    dialedNumber.append(ch)
                    tvDialNumber?.text = dialedNumber.toString()
                }
            }
        }
        findViewById<View>(R.id.btnDialBackspace)?.setOnClickListener {
            if (dialedNumber.isNotEmpty()) {
                dialedNumber.deleteCharAt(dialedNumber.length - 1)
                tvDialNumber?.text = dialedNumber.toString()
            }
        }
        findViewById<View>(R.id.btnDialCall)?.setOnClickListener {
            val num = dialedNumber.toString()
            val uri = if (num.isNotBlank()) Uri.parse("tel:${Uri.encode(num)}") else Uri.parse("tel:")
            val dialIntent = Intent(Intent.ACTION_DIAL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching {
                context.startActivity(dialIntent)
                BridgeLog.i("Dashboard", "Opened dialer for '$num'")
            }.onFailure {
                BridgeLog.w("Dashboard", "Dialer launch failed: ${it.message}")
            }
        }
        findViewById<View>(R.id.btnDialOpenApp)?.setOnClickListener {
            val dialIntent = Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(dialIntent) }
        }
    }

    private fun sendMediaKey(keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        runCatching {
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now + 10L, KeyEvent.ACTION_UP, keyCode, 0))
            BridgeLog.i("Dashboard", "Dispatched media keyCode=$keyCode")
        }.onFailure {
            BridgeLog.w("Dashboard", "Media key dispatch failed: ${it.message}")
        }
    }

    private fun playRadioStation(name: String, streamUrl: String) {
        stopRadio()
        activeRadioStation = name
        isRadioPlaying = false
        tvMiniTrackTitle?.text = name
        tvMiniTrackSub?.text = "Buffering stream..."
        tvFullMusicTitle?.text = name
        tvFullMusicSub?.text = "Connecting to live radio..."
        BridgeLog.i("Dashboard", "Starting live radio: $name ($streamUrl)")

        runCatching {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                setDataSource(streamUrl)
                setOnPreparedListener { player ->
                    player.start()
                    isRadioPlaying = true
                    BridgeLog.i("Dashboard", "Live radio playing: $name")
                    updateMusicUiState()
                }
                setOnErrorListener { _, what, extra ->
                    BridgeLog.w("Dashboard", "Radio stream error ($what/$extra) for $name")
                    isRadioPlaying = false
                    tvMiniTrackSub?.text = "Stream unavailable (check data)"
                    tvFullMusicSub?.text = "Stream unavailable (check mobile data)"
                    true
                }
                prepareAsync()
            }
            radioPlayer = mp
        }.onFailure { e ->
            BridgeLog.w("Dashboard", "Failed to start radio: ${e.message}")
            tvMiniTrackSub?.text = "Radio error: ${e.message}"
        }
    }

    private fun toggleRadioPlayPause() {
        val mp = radioPlayer ?: return
        runCatching {
            if (mp.isPlaying) {
                mp.pause()
                isRadioPlaying = false
            } else {
                mp.start()
                isRadioPlaying = true
            }
            updateMusicUiState()
        }
    }

    private fun stopRadio() {
        runCatching { radioPlayer?.stop() }
        runCatching { radioPlayer?.release() }
        radioPlayer = null
        activeRadioStation = null
        isRadioPlaying = false
        updateMusicUiState()
    }

    private fun pollWebViewMediaState() {
        val wv = ytWebView ?: return
        runCatching {
            wv.evaluateJavascript(
                "(function(){var v=document.querySelector('video');var t=(document.title||'').replace(/\\s*-\\s*YouTube(\\s*Music)?$/i,'').trim();return JSON.stringify({t:t,p:v?!v.paused:false,c:v?Math.floor(v.currentTime||0):0,d:v&&isFinite(v.duration)?Math.floor(v.duration||0):0});})()"
            ) { raw ->
                if (raw == null || raw == "null") return@evaluateJavascript
                val unquoted = org.json.JSONTokener(raw).nextValue() as? String ?: return@evaluateJavascript
                val obj = org.json.JSONObject(unquoted)
                val title = obj.optString("t", "").trim()
                ytLiveTitle = title.ifBlank { null }
                ytLivePlaying = obj.optBoolean("p", false)
                ytLivePosSec = obj.optInt("c", 0)
                ytLiveDurSec = obj.optInt("d", 0)
            }
        }
    }

    private fun readActiveMediaSession(): Triple<String, String, Boolean>? {
        return runCatching {
            val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return null
            val controllers: List<MediaController> = msm.getActiveSessions(null)
            val active = controllers.firstOrNull {
                it.playbackState?.state == PlaybackState.STATE_PLAYING
            } ?: controllers.firstOrNull() ?: return null
            val meta = active.metadata
            val title = meta?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() } ?: return null
            val artist = meta.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
            val pkg = active.packageName.lowercase(Locale.US)
            val src = when {
                pkg.contains("spotify") -> "SPOTIFY"
                pkg.contains("youtube.music") -> "YTMUSIC"
                pkg.contains("youtube") -> "YOUTUBE"
                else -> pkg.substringAfterLast('.').uppercase(Locale.US)
            }
            val playing = active.playbackState?.state == PlaybackState.STATE_PLAYING
            Triple(src, if (artist.isNotBlank()) "$title — $artist" else title, playing)
        }.getOrNull()
    }

    private fun formatTimeMmSs(sec: Int): String {
        val m = (sec / 60).coerceAtLeast(0)
        val s = (sec % 60).coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", m, s)
    }

    private fun updateMusicUiState() {
        val vol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val volPct = (vol * 100) / maxVol
        val sessionInfo = readActiveMediaSession()
        val playing = isRadioPlaying || ytLivePlaying || (sessionInfo?.third == true) || audioManager.isMusicActive

        val stateLabel = when {
            playing -> "● PLAYING"
            activeRadioStation != null || ytLiveTitle != null -> "⏸ PAUSED"
            else -> "AUDIO READY"
        }
        tvMiniMusicState?.text = stateLabel
        tvMiniMusicState?.setTextColor(if (playing) 0xFF4ADE80.toInt() else 0xFF94A3B8.toInt())

        btnMiniPlayPause?.text = if (playing) "⏸" else "▶"
        btnMiniPlayPause?.setBackgroundResource(if (playing) R.drawable.bg_dock_btn_active else R.drawable.bg_green_btn)

        val routeShort = if (CarPlayAudioStreamer.isAudioPortOpen) "Car AAC" else "Phone"
        tvMiniVolume?.text = "Vol $volPct% • $routeShort"
        tvFullMusicBadge?.text = "$stateLabel • VOL $volPct% • $routeShort"

        val activeSrc = when {
            activeRadioStation != null -> "RADIO"
            sessionInfo != null -> sessionInfo.first
            ytLivePlaying || (ytLiveTitle != null && lastMediaSource in listOf("YOUTUBE", "YTMUSIC")) -> lastMediaSource
            playing && lastMediaSource != "MEDIA" -> lastMediaSource
            playing -> "MEDIA"
            else -> lastMediaSource
        }

        val badgeText = when (activeSrc) {
            "SPOTIFY" -> "SPOTIFY"
            "YTMUSIC" -> "YT MUSIC"
            "YOUTUBE" -> "YOUTUBE"
            "RADIO" -> "CAR RADIO"
            else -> "PHONE MEDIA"
        }
        val badgeColor = when (activeSrc) {
            "SPOTIFY" -> 0xFF4ADE80.toInt()
            "YTMUSIC", "YOUTUBE" -> 0xFFF87171.toInt()
            "RADIO" -> 0xFF38BDF8.toInt()
            else -> 0xFFCBD5E1.toInt()
        }
        tvMiniSourceBadge?.text = badgeText
        tvMiniSourceBadge?.setTextColor(badgeColor)

        btnMiniSpotify?.setBackgroundResource(if (activeSrc == "SPOTIFY") R.drawable.bg_dock_btn_active else R.drawable.bg_pill_btn)
        btnMiniYtMusic?.setBackgroundResource(if (activeSrc == "YTMUSIC") R.drawable.bg_dock_btn_active else R.drawable.bg_pill_btn)
        btnMiniYouTube?.setBackgroundResource(if (activeSrc == "YOUTUBE") R.drawable.bg_dock_btn_active else R.drawable.bg_pill_btn)
        btnMiniRadio?.setBackgroundResource(if (activeSrc == "RADIO") R.drawable.bg_dock_btn_active else R.drawable.bg_pill_btn)

        when {
            activeRadioStation != null -> {
                tvMiniTrackTitle?.text = activeRadioStation
                tvFullMusicTitle?.text = activeRadioStation
                val sub = if (isRadioPlaying) "Streaming Live Car Radio" else "Paused • Tap ▶ to resume"
                tvMiniTrackSub?.text = sub
                tvFullMusicSub?.text = sub
                progressMiniMedia?.isIndeterminate = isRadioPlaying
                if (!isRadioPlaying) progressMiniMedia?.progress = 0
            }
            sessionInfo != null -> {
                tvMiniTrackTitle?.text = sessionInfo.second
                tvFullMusicTitle?.text = sessionInfo.second
                val sub = if (sessionInfo.third) "Playing via CarPlay AAC" else "Paused • Tap ▶ to resume"
                tvMiniTrackSub?.text = sub
                tvFullMusicSub?.text = sub
                progressMiniMedia?.isIndeterminate = sessionInfo.third
            }
            ytLiveTitle != null && activeSrc in listOf("YOUTUBE", "YTMUSIC") -> {
                tvMiniTrackTitle?.text = ytLiveTitle
                tvFullMusicTitle?.text = ytLiveTitle
                val timeStr = if (ytLiveDurSec > 0) "${formatTimeMmSs(ytLivePosSec)} / ${formatTimeMmSs(ytLiveDurSec)}" else if (ytLivePlaying) "Playing" else "Paused"
                tvMiniTrackSub?.text = "$timeStr • CarPlay AAC"
                tvFullMusicSub?.text = "$timeStr • CarPlay AAC"
                progressMiniMedia?.isIndeterminate = false
                progressMiniMedia?.progress = if (ytLiveDurSec > 0) ((ytLivePosSec * 100) / ytLiveDurSec).coerceIn(0, 100) else 0
            }
            else -> {
                tvMiniTrackTitle?.text = if (playing) "$badgeText Playing" else "Ready for Media"
                tvFullMusicTitle?.text = if (playing) "$badgeText Playing" else "Phone Media / Car Radio"
                val sub = if (playing) "⏮  ▶/⏸  ⏭  •  -10s / +10s" else "Tap Spotify, YTM, YT, or Radio"
                tvMiniTrackSub?.text = sub
                tvFullMusicSub?.text = sub
                progressMiniMedia?.isIndeterminate = playing
                if (!playing) progressMiniMedia?.progress = 0
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startGpsTracking() {
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) {
            BridgeLog.w("Dashboard", "Location permission not granted; map will stay on default coordinates")
            return
        }
        runCatching {
            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            var bestLast: Location? = null
            for (p in providers) {
                if (locationManager.isProviderEnabled(p)) {
                    locationManager.requestLocationUpdates(p, 1_000L, 1f, locationListener, Looper.getMainLooper())
                    val last = locationManager.getLastKnownLocation(p)
                    if (last != null && (bestLast == null || last.time > bestLast.time)) {
                        bestLast = last
                    }
                }
            }
            bestLast?.let { applyLocation(it) }
            BridgeLog.i("Dashboard", "Live GPS tracking started (initialFix=${bestLast != null})")
        }.onFailure {
            BridgeLog.w("Dashboard", "GPS listener setup warning: ${it.message}")
        }
    }

    private fun stopGpsTracking() {
        runCatching { locationManager.removeUpdates(locationListener) }
    }

    private fun applyLocation(location: Location) {
        val speedKmh = (location.speed * 3.6f).toInt().coerceAtLeast(0)
        tvSpeed?.text = "$speedKmh km/h"
        carMapView?.updateGpsLocation(
            lat = location.latitude,
            lon = location.longitude,
            speedMps = location.speed,
            bearing = location.bearing
        )
    }

    private fun launchAppOrUri(packageName: String, fallbackUri: Uri) {
        val pm = context.packageManager
        val launchIntent = pm.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_VIEW, fallbackUri)
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching {
            context.startActivity(launchIntent)
            BridgeLog.i("Dashboard", "Quick-launched $packageName")
        }.onFailure {
            BridgeLog.w("Dashboard", "Could not launch $packageName: ${it.message}")
        }
    }
}
