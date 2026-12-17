package com.example.carplaybridge

import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.View
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Wide-aspect (1152 x 432) automotive launcher Presentation rendered onto the VirtualDisplay.
 * Displays a live clock, date, bridge telemetry, and quick-launch tiles for Maps, Spotify, and Phone.
 */
class CarDashboardPresentation(
    outerContext: Context,
    display: Display
) : Presentation(outerContext, display) {

    private val handler = Handler(Looper.getMainLooper())
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("EEEE, MMM d", Locale.getDefault())

    private var tvClock: TextView? = null
    private var tvDate: TextView? = null
    private var tvStatus: TextView? = null
    private var tvMetrics: TextView? = null
    private var rootView: View? = null
    private var frameCounter: Int = 0

    private val framePump = object : Runnable {
        override fun run() {
            frameCounter++
            // Keep surface actively producing frames (~30 fps) so hardware decoders stay locked
            rootView?.invalidate()
            if (frameCounter % 30 == 0) {
                val now = Date()
                tvClock?.text = timeFormat.format(now)
                tvDate?.text = dateFormat.format(now)
                val status = BridgeStateBus.status.value
                tvStatus?.text = "7090P Bridge • ${status.stage.name} • ${String.format(Locale.US, "%.1f", status.fps)} fps"
                tvMetrics?.text = "SSID: ${status.ssid ?: "carplaywifi"}  |  ${status.headUnitIp}:${status.videoPort ?: 7001}  |  ${status.bitrateKbps} kbps"
            }
            handler.postDelayed(this, 33L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.presentation_car_dashboard)

        rootView = window?.decorView
        tvClock = findViewById(R.id.tvDashClock)
        tvDate = findViewById(R.id.tvDashDate)
        tvStatus = findViewById(R.id.tvDashStatus)
        tvMetrics = findViewById(R.id.tvDashMetrics)
        val now = Date()
        tvClock?.text = timeFormat.format(now)
        tvDate?.text = dateFormat.format(now)

        findViewById<View>(R.id.tileMaps)?.setOnClickListener {
            launchAppOrUri("com.google.android.apps.maps", Uri.parse("geo:0,0"))
        }
        findViewById<View>(R.id.tileSpotify)?.setOnClickListener {
            launchAppOrUri("com.spotify.music", Uri.parse("spotify:"))
        }
        findViewById<View>(R.id.tilePhone)?.setOnClickListener {
            val dialIntent = Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(dialIntent) }
                .onFailure { BridgeLog.w("Dashboard", "Unable to open Phone dialer: ${it.message}") }
        }
    }

    override fun onStart() {
        super.onStart()
        handler.post(framePump)
    }

    override fun onStop() {
        handler.removeCallbacks(framePump)
        super.onStop()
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
