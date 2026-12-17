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
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.tan

/**
 * Native dark-mode automotive slippy-tile map (CartoDB DarkMatter / OpenStreetMap)
 * rendered directly on Android Canvas so it always projects cleanly onto VirtualDisplay -> H.264
 * without WebView/SurfaceView compositor issues.
 *
 * Supports:
 * - Real-time GPS blue car chevron + heading + accuracy ring
 * - Smooth 1-finger touch drag/pan directly from 7090P HID touch events
 * - Zoom in/out, Recenter/Follow-Me mode
 * - Real driving routes via OSRM (tap destination or long-press map)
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
        // Default initial view (Skopje center) until first live GPS lock arrives
        private const val DEFAULT_LAT = 41.9981
        private const val DEFAULT_LON = 21.4254
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val tileExecutor = Executors.newFixedThreadPool(4)
    private val inFlightTiles = Collections.synchronizedSet(HashSet<String>())
    private val tileCache = object : LruCache<String, Bitmap>(110) {}

    // Map viewport state
    private var centerLat: Double = DEFAULT_LAT
    private var centerLon: Double = DEFAULT_LON
    private var zoom: Int = 15
    private var followGps: Boolean = true

    // Live GPS state
    private var hasGpsFix: Boolean = false
    private var gpsLat: Double = DEFAULT_LAT
    private var gpsLon: Double = DEFAULT_LON
    private var gpsBearing: Float = 0f
    private var gpsSpeedKmh: Int = 0

    // Optional OSRM route polyline
    private var routePoints: List<Pair<Double, Double>> = emptyList()
    private var routeSummary: String? = null
    private var destinationLatLon: Pair<Double, Double>? = null

    var onStatusChanged: ((String) -> Unit)? = null

    // Touch pan state
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downTouchX = 0f
    private var downTouchY = 0f
    private var isDragging = false

    // Paints
    private val bgPaint = Paint().apply { color = Color.parseColor("#0D121B") }
    private val gridPaint = Paint().apply {
        color = Color.parseColor("#182233")
        strokeWidth = 1.5f
    }
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        // Hue-preserving automotive dark-mode filter for crisp OSM street tiles
        val invert = ColorMatrix(
            floatArrayOf(
                -0.92f, 0f, 0f, 0f, 238f,
                0f, -0.92f, 0f, 0f, 242f,
                0f, 0f, -0.88f, 0f, 246f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        val hue180 = ColorMatrix(
            floatArrayOf(
                -0.574f, 1.430f, 0.144f, 0f, 0f,
                0.426f, 0.430f, 0.144f, 0f, 0f,
                0.426f, 1.430f, -0.856f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
        )
        invert.postConcat(hue180)
        colorFilter = ColorMatrixColorFilter(invert)
    }
    private val routeGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 56, 189, 248)
        style = Paint.Style.STROKE
        strokeWidth = 16f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val routeLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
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
        strokeWidth = 3f
    }
    private val watermarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 200, 210, 225)
        textSize = 11f
    }

    fun updateGpsLocation(lat: Double, lon: Double, speedMps: Float, bearing: Float) {
        hasGpsFix = true
        gpsLat = lat
        gpsLon = lon
        gpsSpeedKmh = (speedMps * 3.6f).toInt().coerceAtLeast(0)
        if (speedMps > 0.8f) {
            gpsBearing = bearing
        }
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
        }
        notifyStatus()
        invalidate()
    }

    fun clearRoute() {
        routePoints = emptyList()
        destinationLatLon = null
        routeSummary = null
        notifyStatus()
        invalidate()
    }

    /**
     * Finds a nearby POI via Overpass/Nominatim or routes directly to a tapped point via OSRM.
     */
    fun routeToNearbyQuery(label: String, query: String) {
        val originLat = if (hasGpsFix) gpsLat else centerLat
        val originLon = if (hasGpsFix) gpsLon else centerLon
        routeSummary = "Searching $label..."
        notifyStatus()

        tileExecutor.execute {
            runCatching {
                val delta = 0.08
                val viewbox = "${originLon - delta},${originLat + delta},${originLon + delta},${originLat - delta}"
                val searchUrl = "https://nominatim.openstreetmap.org/search?format=json&limit=1&bounded=1&viewbox=$viewbox&q=$query"
                val jsonText = httpGetText(searchUrl)
                val arr = org.json.JSONArray(jsonText)
                if (arr.length() == 0) {
                    mainHandler.post {
                        routeSummary = "No nearby $label found"
                        notifyStatus()
                    }
                    return@execute
                }
                val first = arr.getJSONObject(0)
                val dLat = first.getDouble("lat")
                val dLon = first.getDouble("lon")
                val name = first.optString("name").ifBlank { label }
                fetchOsrmRoute(originLat, originLon, dLat, dLon, name)
            }.onFailure { e ->
                BridgeLog.w(LOG_TAG, "Nearby search failed for '$query': ${e.message}")
                mainHandler.post {
                    routeSummary = "Search unavailable (offline?)"
                    notifyStatus()
                }
            }
        }
    }

    fun routeToPoint(destLat: Double, destLon: Double, label: String = "Pin") {
        val originLat = if (hasGpsFix) gpsLat else centerLat
        val originLon = if (hasGpsFix) gpsLon else centerLon
        routeSummary = "Routing to $label..."
        notifyStatus()
        tileExecutor.execute {
            fetchOsrmRoute(originLat, originLon, destLat, destLon, label)
        }
    }

    private fun fetchOsrmRoute(oLat: Double, oLon: Double, dLat: Double, dLon: Double, label: String) {
        runCatching {
            val url = "https://router.project-osrm.org/route/v1/driving/$oLon,$oLat;$dLon,$dLat?overview=full&geometries=geojson"
            val obj = JSONObject(httpGetText(url))
            val routes = obj.optJSONArray("routes")
            if (routes == null || routes.length() == 0) {
                mainHandler.post {
                    routeSummary = "No route to $label"
                    notifyStatus()
                }
                return
            }
            val r0 = routes.getJSONObject(0)
            val distKm = r0.optDouble("distance", 0.0) / 1000.0
            val durMin = (r0.optDouble("duration", 0.0) / 60.0).toInt().coerceAtLeast(1)
            val coords = r0.getJSONObject("geometry").getJSONArray("coordinates")
            val pts = ArrayList<Pair<Double, Double>>(coords.length())
            for (i in 0 until coords.length()) {
                val c = coords.getJSONArray(i)
                pts.add(c.getDouble(1) to c.getDouble(0)) // lat, lon
            }
            mainHandler.post {
                routePoints = pts
                destinationLatLon = dLat to dLon
                followGps = false
                centerLat = (oLat + dLat) / 2.0
                centerLon = (oLon + dLon) / 2.0
                zoom = when {
                    distKm < 1.5 -> 15
                    distKm < 5.0 -> 13
                    distKm < 18.0 -> 11
                    else -> 10
                }
                routeSummary = String.format("%s • %.1f km • %d min", label, distKm, durMin)
                notifyStatus()
                invalidate()
            }
        }.onFailure { e ->
            BridgeLog.w(LOG_TAG, "OSRM route error: ${e.message}")
            mainHandler.post {
                routeSummary = "Route error"
                notifyStatus()
            }
        }
    }

    private fun notifyStatus() {
        val status = when {
            routeSummary != null -> routeSummary!!
            hasGpsFix -> String.format("GPS Live • %d km/h • Z%d%s", gpsSpeedKmh, zoom, if (followGps) "" else " • Free")
            else -> "Waiting for GPS • Z$zoom"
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
                    // Quick tap on map drops a pin & routes there if long-ish, or just centers slightly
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

        canvas.drawRect(0f, 0f, w, h, bgPaint)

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
                val key = "$zoom/$wrappedTx/$ty"
                val bmp = tileCache.get(key)
                if (bmp != null && !bmp.isRecycled) {
                    dst.set(drawX, drawY, drawX + TILE_SIZE + 0.5f, drawY + TILE_SIZE + 0.5f)
                    canvas.drawBitmap(bmp, null, dst, tilePaint)
                } else {
                    // Subtle grid placeholder while tile streams in over LTE
                    canvas.drawRect(drawX, drawY, drawX + TILE_SIZE, drawY + TILE_SIZE, gridPaint)
                    requestTile(zoom, wrappedTx, ty, key)
                }
            }
        }

        // Draw active OSRM route polyline
        if (routePoints.size >= 2) {
            val path = Path()
            routePoints.forEachIndexed { idx, (lat, lon) ->
                val sx = (lonToWorldX(lon, zoom) - originWorldX).toFloat()
                val sy = (latToWorldY(lat, zoom) - originWorldY).toFloat()
                if (idx == 0) path.moveTo(sx, sy) else path.lineTo(sx, sy)
            }
            canvas.drawPath(path, routeGlowPaint)
            canvas.drawPath(path, routeLinePaint)
        }

        // Draw destination marker
        destinationLatLon?.let { (dLat, dLon) ->
            val dx = (lonToWorldX(dLon, zoom) - originWorldX).toFloat()
            val dy = (latToWorldY(dLat, zoom) - originWorldY).toFloat()
            canvas.drawCircle(dx, dy, 11f, destPinPaint)
            canvas.drawCircle(dx, dy, 11f, destPinStroke)
        }

        // Draw live GPS car chevron / dot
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

        canvas.drawText("© OpenStreetMap", 10f, h - 10f, watermarkPaint)
    }

    private fun requestTile(z: Int, x: Int, y: Int, key: String) {
        if (!inFlightTiles.add(key)) return
        tileExecutor.execute {
            try {
                // Free zero-API-key OpenStreetMap tiles (with Esri World Street Map fallback)
                val primaryUrl = "https://tile.openstreetmap.org/$z/$x/$y.png"
                val fallbackUrl = "https://server.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/$z/$y/$x"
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

    private fun httpGetText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6_000
            readTimeout = 6_000
            setRequestProperty("User-Agent", "CarPlayBridge-7090P/1.0 (Android)")
        }
        return try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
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
