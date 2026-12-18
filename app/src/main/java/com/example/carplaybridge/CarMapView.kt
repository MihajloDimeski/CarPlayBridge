package com.example.carplaybridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.LruCache
import android.view.MotionEvent
import android.view.View
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.tan

/**
 * Native 100% free, zero-API-key automotive slippy-tile map rendered directly on Android Canvas.
 * Supports:
 * - 3 map styles: DARK (OSM dark car theme), DAY (bright OSM), SATELLITE (Esri World Imagery)
 * - Live GPS blue car chevron + heading + accuracy halo
 * - Smooth 1-finger drag pan + zoom + recenter + long-press to route anywhere
 * - Full OSRM turn-by-turn route rendering synced via CarNavigationBus
 */
class CarMapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val LOG_TAG = "Map"
        private const val TILE_SIZE = 256f
        private const val MIN_ZOOM = 4
        private const val MAX_ZOOM = 18
        private const val DEFAULT_LAT = 41.9981
        private const val DEFAULT_LON = 21.4254
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val tileExecutor = Executors.newFixedThreadPool(4)
    private val inFlightTiles = Collections.synchronizedSet(HashSet<String>())
    private val tileCache = object : LruCache<String, Bitmap>(120) {}

    // Viewport state
    private var centerLat: Double = DEFAULT_LAT
    private var centerLon: Double = DEFAULT_LON
    private var zoom: Int = 15
    private var followGps: Boolean = true
    private var tileStyle: MapTileStyle = MapTileStyle.DARK

    // Live GPS state
    private var hasGpsFix: Boolean = false
    private var gpsLat: Double = DEFAULT_LAT
    private var gpsLon: Double = DEFAULT_LON
    private var gpsBearing: Float = 0f
    private var gpsSpeedKmh: Int = 0

    // Route & preview pin state
    private var activeRoute: ActiveRoute? = null
    private var previewPin: Triple<Double, Double, String>? = null
    private var statusOverride: String? = null

    var onStatusChanged: ((String) -> Unit)? = null
    var onRouteChanged: ((ActiveRoute?) -> Unit)? = null

    // Touch pan state
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downTouchX = 0f
    private var downTouchY = 0f
    private var isDragging = false

    // Paints
    private val bgDarkPaint = Paint().apply { color = Color.parseColor("#0D121B") }
    private val bgDayPaint = Paint().apply { color = Color.parseColor("#E5E7EB") }
    private val gridPaint = Paint().apply {
        color = Color.parseColor("#1D293D")
        strokeWidth = 1.5f
    }
    private val darkTileFilter = ColorMatrixColorFilter(
        ColorMatrix(
            floatArrayOf(
                -0.92f, 0f, 0f, 0f, 238f,
                0f, -0.92f, 0f, 0f, 242f,
                0f, 0f, -0.88f, 0f, 246f,
                0f, 0f, 0f, 1f, 0f
            )
        ).apply {
            postConcat(
                ColorMatrix(
                    floatArrayOf(
                        -0.574f, 1.430f, 0.144f, 0f, 0f,
                        0.426f, 0.430f, 0.144f, 0f, 0f,
                        0.426f, 1.430f, -0.856f, 0f, 0f,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
        }
    )
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val routeCasingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0369A1")
        style = Paint.Style.STROKE
        strokeWidth = 14f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val routeLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val stepDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val stepRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0284C7")
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }
    private val gpsHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(65, 56, 189, 248)
        style = Paint.Style.FILL
    }
    private val gpsOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val gpsInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0EA5E9")
        style = Paint.Style.FILL
    }
    private val destPinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F97316")
        style = Paint.Style.FILL
    }
    private val destPinStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }
    private val pinLabelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 15, 23, 42)
        style = Paint.Style.FILL
    }
    private val pinLabelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 14f
        isFakeBoldText = true
    }
    private val watermarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 200, 210, 225)
        textSize = 11f
    }

    fun setTileStyle(style: MapTileStyle) {
        tileStyle = style
        notifyStatus()
        invalidate()
    }

    fun getTileStyle(): MapTileStyle = tileStyle

    fun updateGpsLocation(lat: Double, lon: Double, speedMps: Float, bearing: Float) {
        hasGpsFix = true
        gpsLat = lat
        gpsLon = lon
        gpsSpeedKmh = (speedMps * 3.6f).toInt().coerceAtLeast(0)
        if (speedMps > 0.8f) {
            gpsBearing = bearing
        }
        CarNavigationBus.updateGps(lat, lon)
        activeRoute = CarNavigationBus.activeRoute.value
        if (followGps) {
            centerLat = lat
            centerLon = lon
        }
        notifyStatus()
        postInvalidate()
    }

    fun zoomIn() {
        if (zoom < MAX_ZOOM) {
            zoom++
            notifyStatus()
            invalidate()
        }
    }

    fun zoomOut() {
        if (zoom > MIN_ZOOM) {
            zoom--
            notifyStatus()
            invalidate()
        }
    }

    fun recenterOnGps() {
        followGps = true
        if (hasGpsFix) {
            centerLat = gpsLat
            centerLon = gpsLon
            if (zoom < 15) zoom = 16
        }
        notifyStatus()
        invalidate()
    }

    fun previewLocation(lat: Double, lon: Double, label: String) {
        followGps = false
        centerLat = lat
        centerLon = lon
        zoom = 16
        previewPin = Triple(lat, lon, label)
        statusOverride = "Showing: $label"
        notifyStatus()
        invalidate()
    }

    fun clearRoute() {
        activeRoute = null
        previewPin = null
        statusOverride = null
        CarNavigationBus.setActiveRoute(null)
        onRouteChanged?.invoke(null)
        notifyStatus()
        invalidate()
    }

    fun routeToNearbyQuery(label: String, query: String) {
        val oLat = if (hasGpsFix) gpsLat else centerLat
        val oLon = if (hasGpsFix) gpsLon else centerLon
        statusOverride = "Searching $label..."
        CarNavigationBus.setStatusText("Searching $label...")
        notifyStatus()

        tileExecutor.execute {
            val places = CarNavigationBus.searchPlaces(query, oLat, oLon, limit = 1)
            val first = places.firstOrNull()
            if (first == null) {
                mainHandler.post {
                    statusOverride = "No nearby $label found"
                    notifyStatus()
                }
                return@execute
            }
            fetchAndApplyRoute(oLat, oLon, first.lat, first.lon, first.name)
        }
    }

    fun routeToPoint(destLat: Double, destLon: Double, label: String = "Pinned Spot") {
        val oLat = if (hasGpsFix) gpsLat else centerLat
        val oLon = if (hasGpsFix) gpsLon else centerLon
        statusOverride = "Routing to $label..."
        CarNavigationBus.setStatusText("Routing to $label...")
        notifyStatus()
        tileExecutor.execute {
            fetchAndApplyRoute(oLat, oLon, destLat, destLon, label)
        }
    }

    private fun fetchAndApplyRoute(oLat: Double, oLon: Double, dLat: Double, dLon: Double, label: String) {
        runCatching {
            val route = CarNavigationBus.fetchTurnByTurnRoute(oLat, oLon, dLat, dLon, label)
            mainHandler.post {
                if (route == null) {
                    statusOverride = "No driving route to $label"
                    CarNavigationBus.setStatusText("No route found")
                    notifyStatus()
                    return@post
                }
                activeRoute = route
                previewPin = null
                statusOverride = null
                followGps = false
                centerLat = (oLat + dLat) / 2.0
                centerLon = (oLon + dLon) / 2.0
                zoom = when {
                    route.totalDistanceKm < 1.2 -> 15
                    route.totalDistanceKm < 3.5 -> 14
                    route.totalDistanceKm < 8.0 -> 13
                    route.totalDistanceKm < 20.0 -> 11
                    else -> 10
                }
                CarNavigationBus.setActiveRoute(route)
                onRouteChanged?.invoke(route)
                notifyStatus()
                invalidate()
            }
        }.onFailure { e ->
            BridgeLog.w(LOG_TAG, "OSRM route error: ${e.message}")
            mainHandler.post {
                statusOverride = "Route error (check data)"
                CarNavigationBus.setStatusText("Route error")
                notifyStatus()
            }
        }
    }

    fun syncRouteFromBus(route: ActiveRoute?) {
        activeRoute = route
        invalidate()
    }

    private fun notifyStatus() {
        val route = activeRoute
        val status = when {
            statusOverride != null -> statusOverride!!
            route != null -> String.format(
                Locale.US,
                "%s • %.1f km • %d min • ETA %s",
                route.destinationName,
                route.totalDistanceKm,
                route.totalDurationMin,
                route.etaText
            )
            hasGpsFix -> String.format(
                Locale.US,
                "%s • %d km/h • Z%d%s",
                tileStyle.label,
                gpsSpeedKmh,
                zoom,
                if (followGps) "" else " • Free"
            )
            else -> "${tileStyle.label} Map • Z$zoom"
        }
        onStatusChanged?.invoke(status)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                downTouchX = event.x
                downTouchY = event.y
                isDragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - lastTouchX
                val dy = event.y - lastTouchY
                if (hypot((event.x - downTouchX).toDouble(), (event.y - downTouchY).toDouble()) > 8.0) {
                    isDragging = true
                    followGps = false
                }
                if (isDragging) {
                    val centerPxX = lonToWorldX(centerLon, zoom) - dx
                    val centerPxY = latToWorldY(centerLat, zoom) - dy
                    centerLon = worldXToLon(centerPxX, zoom)
                    centerLat = worldYToLat(centerPxY, zoom).coerceIn(-85.0, 85.0)
                    lastTouchX = event.x
                    lastTouchY = event.y
                    notifyStatus()
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!isDragging && width > 0 && height > 0) {
                    val tappedWorldX = lonToWorldX(centerLon, zoom) + (event.x - width / 2f)
                    val tappedWorldY = latToWorldY(centerLat, zoom) + (event.y - height / 2f)
                    val tapLat = worldYToLat(tappedWorldY, zoom)
                    val tapLon = worldXToLon(tappedWorldX, zoom)
                    if (event.eventTime - event.downTime >= 450L) {
                        routeToPoint(tapLat, tapLon, "Pinned Spot")
                    }
                }
                isDragging = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRect(0f, 0f, w, h, if (tileStyle == MapTileStyle.DAY) bgDayPaint else bgDarkPaint)
        tilePaint.colorFilter = if (tileStyle == MapTileStyle.DARK) darkTileFilter else null

        val centerWorldX = lonToWorldX(centerLon, zoom)
        val centerWorldY = latToWorldY(centerLat, zoom)
        val originWorldX = centerWorldX - w / 2f
        val originWorldY = centerWorldY - h / 2f

        val maxTileIdx = (1 shl zoom) - 1
        val minTx = floor(originWorldX / TILE_SIZE).toInt()
        val maxTx = floor((originWorldX + w) / TILE_SIZE).toInt()
        val minTy = floor(originWorldY / TILE_SIZE).toInt().coerceAtLeast(0)
        val maxTy = floor((originWorldY + h) / TILE_SIZE).toInt().coerceAtMost(maxTileIdx)

        val tileCount = 1 shl zoom
        val dst = RectF()
        for (ty in minTy..maxTy) {
            for (tx in minTx..maxTx) {
                val wrappedTx = ((tx % tileCount) + tileCount) % tileCount
                val drawX = (tx * TILE_SIZE - originWorldX).toFloat()
                val drawY = (ty * TILE_SIZE - originWorldY).toFloat()
                val key = "${tileStyle.name}/$zoom/$wrappedTx/$ty"
                val bmp = tileCache.get(key)
                if (bmp != null && !bmp.isRecycled) {
                    dst.set(drawX, drawY, drawX + TILE_SIZE + 0.5f, drawY + TILE_SIZE + 0.5f)
                    canvas.drawBitmap(bmp, null, dst, tilePaint)
                } else {
                    canvas.drawRect(drawX, drawY, drawX + TILE_SIZE, drawY + TILE_SIZE, gridPaint)
                    requestTile(tileStyle, zoom, wrappedTx, ty, key)
                }
            }
        }

        // Draw active route polyline + next turn marker + destination pin
        activeRoute?.let { route ->
            if (route.polyline.size >= 2) {
                val path = Path()
                route.polyline.forEachIndexed { idx, (lat, lon) ->
                    val sx = (lonToWorldX(lon, zoom) - originWorldX).toFloat()
                    val sy = (latToWorldY(lat, zoom) - originWorldY).toFloat()
                    if (idx == 0) path.moveTo(sx, sy) else path.lineTo(sx, sy)
                }
                canvas.drawPath(path, routeCasingPaint)
                canvas.drawPath(path, routeLinePaint)
            }
            route.steps.getOrNull(route.currentStepIndex)?.let { step ->
                val sx = (lonToWorldX(step.lon, zoom) - originWorldX).toFloat()
                val sy = (latToWorldY(step.lat, zoom) - originWorldY).toFloat()
                canvas.drawCircle(sx, sy, 8f, stepDotPaint)
                canvas.drawCircle(sx, sy, 8f, stepRingPaint)
            }
            drawPin(
                canvas,
                (lonToWorldX(route.destLon, zoom) - originWorldX).toFloat(),
                (latToWorldY(route.destLat, zoom) - originWorldY).toFloat(),
                route.destinationName
            )
        }

        // Draw preview pin if inspecting a searched location
        previewPin?.let { (pLat, pLon, label) ->
            drawPin(
                canvas,
                (lonToWorldX(pLon, zoom) - originWorldX).toFloat(),
                (latToWorldY(pLat, zoom) - originWorldY).toFloat(),
                label
            )
        }

        // Draw live GPS car chevron
        val carLat = if (hasGpsFix) gpsLat else centerLat
        val carLon = if (hasGpsFix) gpsLon else centerLon
        val carX = (lonToWorldX(carLon, zoom) - originWorldX).toFloat()
        val carY = (latToWorldY(carLat, zoom) - originWorldY).toFloat()
        canvas.drawCircle(carX, carY, 26f, gpsHaloPaint)
        canvas.save()
        canvas.translate(carX, carY)
        canvas.rotate(gpsBearing)
        val chevron = Path().apply {
            moveTo(0f, -15f)
            lineTo(12f, 12f)
            lineTo(0f, 6f)
            lineTo(-12f, 12f)
            close()
        }
        canvas.drawPath(chevron, gpsOuterPaint)
        canvas.scale(0.72f, 0.72f)
        canvas.drawPath(chevron, gpsInnerPaint)
        canvas.restore()

        val credit = if (tileStyle == MapTileStyle.SATELLITE) "© Esri Imagery" else "© OpenStreetMap"
        canvas.drawText(credit, 10f, h - 10f, watermarkPaint)
    }

    private fun drawPin(canvas: Canvas, px: Float, py: Float, label: String) {
        canvas.drawCircle(px, py, 11f, destPinPaint)
        canvas.drawCircle(px, py, 11f, destPinStroke)
        val shortLabel = label.take(22)
        val tw = pinLabelTextPaint.measureText(shortLabel)
        val rect = RectF(px - tw / 2f - 8f, py - 38f, px + tw / 2f + 8f, py - 16f)
        canvas.drawRoundRect(rect, 8f, 8f, pinLabelBgPaint)
        canvas.drawText(shortLabel, px - tw / 2f, py - 22f, pinLabelTextPaint)
    }

    private fun requestTile(style: MapTileStyle, z: Int, x: Int, y: Int, key: String) {
        if (!inFlightTiles.add(key)) return
        tileExecutor.execute {
            try {
                val primaryUrl = when (style) {
                    MapTileStyle.SATELLITE ->
                        "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/$z/$y/$x"
                    MapTileStyle.DARK, MapTileStyle.DAY ->
                        "https://tile.openstreetmap.org/$z/$x/$y.png"
                }
                val fallbackUrl =
                    "https://server.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/$z/$y/$x"
                val bmp = downloadBitmap(primaryUrl) ?: downloadBitmap(fallbackUrl)
                if (bmp != null) {
                    tileCache.put(key, bmp)
                    mainHandler.post { invalidate() }
                }
            } catch (_: Exception) {
                // Keep placeholder silently if offline
            } finally {
                inFlightTiles.remove(key)
            }
        }
    }

    private fun downloadBitmap(urlStr: String): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 5_000
                setRequestProperty("User-Agent", "CarPlayBridge-7090P/1.0 (Android)")
            }
            if (conn.responseCode == 200) {
                conn.inputStream.use { BitmapFactory.decodeStream(it) }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun lonToWorldX(lon: Double, z: Int): Double {
        val n = 2.0.pow(z)
        return ((lon + 180.0) / 360.0) * n * TILE_SIZE
    }

    private fun latToWorldY(lat: Double, z: Int): Double {
        val rad = Math.toRadians(lat.coerceIn(-85.0511, 85.0511))
        val n = 2.0.pow(z)
        return (1.0 - ln(tan(rad) + 1.0 / cos(rad)) / PI) / 2.0 * n * TILE_SIZE
    }

    private fun worldXToLon(wx: Double, z: Int): Double {
        val n = 2.0.pow(z)
        return (wx / (n * TILE_SIZE)) * 360.0 - 180.0
    }

    private fun worldYToLat(wy: Double, z: Int): Double {
        val n = 2.0.pow(z)
        val y = PI * (1.0 - 2.0 * wy / (n * TILE_SIZE))
        return Math.toDegrees(atan(sinh(y)))
    }

    fun shutdown() {
        runCatching { tileExecutor.shutdownNow() }
    }
}
