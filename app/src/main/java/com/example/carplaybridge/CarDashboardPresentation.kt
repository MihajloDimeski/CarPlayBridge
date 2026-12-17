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
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Functional 1152x432 CarPlay-style automotive dashboard rendered onto the 7090P VirtualDisplay.
 * Features:
 * - Direct native MotionEvent touch injection from 7090P HID reports (no AccessibilityService required)
 * - Live interactive dark-mode GPS map with pan, zoom, recenter, and nearby OSRM routing
 * - System media controls (Spotify, YouTube Music, etc.) + built-in live Car Radio streamer
 * - Touch phone dialer & quick app launchers
 */
class CarDashboardPresentation(
    outerContext: Context,
    display: Display
) : Presentation(outerContext, display) {

    private enum class DashboardTab {
        HOME, MAP, MUSIC, PHONE
    }

    private val handler = Handler(Looper.getMainLooper())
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

    private var btnDockHome: TextView? = null
    private var btnDockMap: TextView? = null
    private var btnDockMusic: TextView? = null
    private var btnDockPhone: TextView? = null

    private var stageMapSplit: View? = null
    private var colHomeRight: View? = null
    private var stageMusicFull: View? = null
    private var stagePhoneFull: View? = null

    private var tvMiniMusicState: TextView? = null
    private var tvMiniVolume: TextView? = null
    private var tvMiniTrackTitle: TextView? = null
    private var tvMiniTrackSub: TextView? = null
    private var tvFullMusicBadge: TextView? = null
    private var tvFullMusicTitle: TextView? = null
    private var tvFullMusicSub: TextView? = null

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
            // Keep surface actively refreshing (~25-30 fps) for smooth 7090P H.264 lock
            rootView?.invalidate()
            if (frameCounter % 25 == 0) {
                tvClock?.text = timeFormat.format(Date())
                val status = BridgeStateBus.status.value
                tvStatus?.text = String.format(Locale.US, "%.0f fps", status.fps)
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

        btnDockHome = findViewById(R.id.btnDockHome)
        btnDockMap = findViewById(R.id.btnDockMap)
        btnDockMusic = findViewById(R.id.btnDockMusic)
        btnDockPhone = findViewById(R.id.btnDockPhone)

        stageMapSplit = findViewById(R.id.stageMapSplit)
        colHomeRight = findViewById(R.id.colHomeRight)
        stageMusicFull = findViewById(R.id.stageMusicFull)
        stagePhoneFull = findViewById(R.id.stagePhoneFull)

        tvMiniMusicState = findViewById(R.id.tvMiniMusicState)
        tvMiniVolume = findViewById(R.id.tvMiniVolume)
        tvMiniTrackTitle = findViewById(R.id.tvMiniTrackTitle)
        tvMiniTrackSub = findViewById(R.id.tvMiniTrackSub)
        tvFullMusicBadge = findViewById(R.id.tvFullMusicBadge)
        tvFullMusicTitle = findViewById(R.id.tvFullMusicTitle)
        tvFullMusicSub = findViewById(R.id.tvFullMusicSub)

        tvDialNumber = findViewById(R.id.tvDialNumber)
        tvClock?.text = timeFormat.format(Date())

        setupDockNavigation()
        setupMapControls()
        setupMusicControls()
        setupPhoneDialer()
        selectTab(DashboardTab.HOME)
        updateMusicUiState()
    }

    override fun onStart() {
        super.onStart()
        TouchEventBridge.setDashboardTouchHandler { ev -> injectDirectTouch(ev) }
        startGpsTracking()
        handler.post(framePump)
    }

    override fun onStop() {
        TouchEventBridge.setDashboardTouchHandler(null)
        stopGpsTracking()
        stopRadio()
        carMapView?.shutdown()
        handler.removeCallbacks(framePump)
        super.onStop()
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
        btnDockMusic?.setOnClickListener { selectTab(DashboardTab.MUSIC) }
        btnDockPhone?.setOnClickListener { selectTab(DashboardTab.PHONE) }
    }

    private fun selectTab(tab: DashboardTab) {
        activeTab = tab
        styleDockButton(btnDockHome, tab == DashboardTab.HOME)
        styleDockButton(btnDockMap, tab == DashboardTab.MAP)
        styleDockButton(btnDockMusic, tab == DashboardTab.MUSIC)
        styleDockButton(btnDockPhone, tab == DashboardTab.PHONE)

        when (tab) {
            DashboardTab.HOME -> {
                stageMapSplit?.visibility = View.VISIBLE
                colHomeRight?.visibility = View.VISIBLE
                stageMusicFull?.visibility = View.GONE
                stagePhoneFull?.visibility = View.GONE
            }
            DashboardTab.MAP -> {
                stageMapSplit?.visibility = View.VISIBLE
                colHomeRight?.visibility = View.GONE
                stageMusicFull?.visibility = View.GONE
                stagePhoneFull?.visibility = View.GONE
            }
            DashboardTab.MUSIC -> {
                stageMapSplit?.visibility = View.GONE
                stageMusicFull?.visibility = View.VISIBLE
                stagePhoneFull?.visibility = View.GONE
            }
            DashboardTab.PHONE -> {
                stageMapSplit?.visibility = View.GONE
                stageMusicFull?.visibility = View.GONE
                stagePhoneFull?.visibility = View.VISIBLE
            }
        }
        BridgeLog.i("Dashboard", "Switched CarPlay tab -> ${tab.name}")
    }

    private fun styleDockButton(btn: TextView?, active: Boolean) {
        btn ?: return
        btn.setBackgroundResource(if (active) R.drawable.bg_dock_btn_active else R.drawable.bg_pill_btn)
        btn.setTextColor(if (active) 0xFFFFFFFF.toInt() else 0xFFCBD5E1.toInt())
    }

    private fun setupMapControls() {
        carMapView?.onStatusChanged = { text ->
            tvMapStatus?.text = text
        }
        findViewById<View>(R.id.btnMapZoomIn)?.setOnClickListener { carMapView?.zoomIn() }
        findViewById<View>(R.id.btnMapZoomOut)?.setOnClickListener { carMapView?.zoomOut() }
        findViewById<View>(R.id.btnMapRecenter)?.setOnClickListener { carMapView?.recenterOnGps() }
        findViewById<View>(R.id.btnPoiGas)?.setOnClickListener {
            carMapView?.routeToNearbyQuery("Gas", "fuel")
        }
        findViewById<View>(R.id.btnPoiCoffee)?.setOnClickListener {
            carMapView?.routeToNearbyQuery("Coffee", "cafe")
        }
        findViewById<View>(R.id.btnPoiParking)?.setOnClickListener {
            carMapView?.routeToNearbyQuery("Parking", "parking")
        }
        findViewById<View>(R.id.btnMapClearRoute)?.setOnClickListener {
            carMapView?.clearRoute()
        }
        findViewById<View>(R.id.btnQuickGMaps)?.setOnClickListener {
            launchAppOrUri("com.google.android.apps.maps", Uri.parse("geo:0,0"))
        }
    }

    private fun setupMusicControls() {
        val playPauseAction = View.OnClickListener {
            if (radioPlayer != null) {
                toggleRadioPlayPause()
            } else {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            }
            handler.postDelayed({ updateMusicUiState() }, 200L)
        }
        val prevAction = View.OnClickListener {
            if (radioPlayer != null) {
                playRadioStation("Groove Salad • Chill", "https://ice2.somafm.com/groovesalad-128-mp3")
            } else {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            }
        }
        val nextAction = View.OnClickListener {
            if (radioPlayer != null) {
                playRadioStation("Beat Blender • House", "https://ice2.somafm.com/beatblender-128-mp3")
            } else {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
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
            launchAppOrUri("com.spotify.music", Uri.parse("spotify:"))
            handler.postDelayed({ sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY) }, 1_200L)
        }
        val ytMusicAction = View.OnClickListener {
            stopRadio()
            launchAppOrUri("com.google.android.apps.youtube.music", Uri.parse("https://music.youtube.com"))
            handler.postDelayed({ sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY) }, 1_200L)
        }

        findViewById<View>(R.id.btnMiniPlayPause)?.setOnClickListener(playPauseAction)
        findViewById<View>(R.id.btnMiniPrev)?.setOnClickListener(prevAction)
        findViewById<View>(R.id.btnMiniNext)?.setOnClickListener(nextAction)
        findViewById<View>(R.id.btnMiniVolDown)?.setOnClickListener(volDownAction)
        findViewById<View>(R.id.btnMiniVolUp)?.setOnClickListener(volUpAction)
        findViewById<View>(R.id.btnMiniSpotify)?.setOnClickListener(spotifyAction)

        findViewById<View>(R.id.btnFullPlayPause)?.setOnClickListener(playPauseAction)
        findViewById<View>(R.id.btnFullPrev)?.setOnClickListener(prevAction)
        findViewById<View>(R.id.btnFullNext)?.setOnClickListener(nextAction)
        findViewById<View>(R.id.btnFullVolDown)?.setOnClickListener(volDownAction)
        findViewById<View>(R.id.btnFullVolUp)?.setOnClickListener(volUpAction)
        findViewById<View>(R.id.btnFullSpotify)?.setOnClickListener(spotifyAction)
        findViewById<View>(R.id.btnFullYtMusic)?.setOnClickListener(ytMusicAction)

        findViewById<View>(R.id.btnQuickRadio)?.setOnClickListener {
            if (isRadioPlaying) {
                stopRadio()
            } else {
                playRadioStation("Groove Salad • Ambient Chill", "https://ice2.somafm.com/groovesalad-128-mp3")
            }
        }
        findViewById<View>(R.id.btnRadioChill)?.setOnClickListener {
            playRadioStation("Groove Salad • Ambient Chill", "https://ice2.somafm.com/groovesalad-128-mp3")
        }
        findViewById<View>(R.id.btnRadioBeats)?.setOnClickListener {
            playRadioStation("Beat Blender • Deep House", "https://ice2.somafm.com/beatblender-128-mp3")
        }
        findViewById<View>(R.id.btnRadioSynth)?.setOnClickListener {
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

    private fun updateMusicUiState() {
        val vol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val volPct = (vol * 100) / maxVol
        val playing = isRadioPlaying || audioManager.isMusicActive

        val stateLabel = if (playing) "● PLAYING" else "AUDIO READY"
        tvMiniMusicState?.text = stateLabel
        tvMiniMusicState?.setTextColor(if (playing) 0xFF4ADE80.toInt() else 0xFF94A3B8.toInt())
        tvMiniVolume?.text = "Vol $volPct%"
        tvFullMusicBadge?.text = "$stateLabel • VOL $volPct%"

        if (activeRadioStation != null) {
            tvMiniTrackTitle?.text = activeRadioStation
            tvFullMusicTitle?.text = activeRadioStation
            val sub = if (isRadioPlaying) "Streaming Live Car Radio" else "Paused • Tap Play to resume"
            tvMiniTrackSub?.text = sub
            tvFullMusicSub?.text = sub
        } else {
            tvMiniTrackTitle?.text = if (playing) "Phone Audio Playing" else "Phone Media / Car Radio"
            tvFullMusicTitle?.text = if (playing) "Phone Audio Playing" else "Phone Media / Car Radio"
            val sub = if (playing) "Use ⏮  ▶/⏸  ⏭ to control playback" else "Tap Spotify, YT Music, or Live Radio"
            tvMiniTrackSub?.text = sub
            tvFullMusicSub?.text = sub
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
            BridgeLog.i("Dashboard", "Live GPS tracking started for CarMapView (initialFix=${bestLast != null})")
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
