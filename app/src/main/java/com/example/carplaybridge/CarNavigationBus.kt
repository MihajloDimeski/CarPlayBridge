package com.example.carplaybridge

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

enum class MapTileStyle(val label: String) {
    DARK("Dark"),
    DAY("Day"),
    SATELLITE("Sat");

    fun next(): MapTileStyle = when (this) {
        DARK -> DAY
        DAY -> SATELLITE
        SATELLITE -> DARK
    }
}

data class SearchPlace(
    val name: String,
    val subtitle: String,
    val lat: Double,
    val lon: Double,
    val distanceKm: Double? = null
)

data class NavStep(
    val instruction: String,
    val arrow: String,
    val roadName: String,
    val distanceM: Double,
    val lat: Double,
    val lon: Double
)

data class ActiveRoute(
    val destinationName: String,
    val destLat: Double,
    val destLon: Double,
    val totalDistanceKm: Double,
    val totalDurationMin: Int,
    val etaText: String,
    val polyline: List<Pair<Double, Double>>,
    val steps: List<NavStep>,
    val currentStepIndex: Int = 0,
    val distanceToNextStepM: Double = 0.0
)

sealed class NavCommand {
    data class RouteTo(val lat: Double, val lon: Double, val name: String) : NavCommand()
    data class PreviewPlace(val lat: Double, val lon: Double, val name: String) : NavCommand()
    data class OpenYouTube(val url: String, val label: String) : NavCommand()
    data object ClearRoute : NavCommand()
    data object Recenter : NavCommand()
    data class SetStyle(val style: MapTileStyle) : NavCommand()
}

/**
 * Shared real-time navigation & geocoding hub bridging MainActivity (phone keyboard search)
 * and CarDashboardPresentation / CarMapView (7090P head unit display).
 * Uses 100% free, zero-API-key Photon + Nominatim geocoding and OSRM turn-by-turn routing.
 */
object CarNavigationBus {

    private const val LOG_TAG = "Nav"

    private val _commands = MutableSharedFlow<NavCommand>(extraBufferCapacity = 16)
    val commands: SharedFlow<NavCommand> = _commands.asSharedFlow()

    private val _activeRoute = MutableStateFlow<ActiveRoute?>(null)
    val activeRoute: StateFlow<ActiveRoute?> = _activeRoute.asStateFlow()

    private val _mapStyle = MutableStateFlow(MapTileStyle.DARK)
    val mapStyle: StateFlow<MapTileStyle> = _mapStyle.asStateFlow()

    private val _navStatusText = MutableStateFlow("Ready")
    val navStatusText: StateFlow<String> = _navStatusText.asStateFlow()

    @Volatile
    var lastKnownLat: Double = 41.9981
        private set

    @Volatile
    var lastKnownLon: Double = 21.4254
        private set

    @Volatile
    var hasGpsFix: Boolean = false
        private set

    fun updateGps(lat: Double, lon: Double) {
        lastKnownLat = lat
        lastKnownLon = lon
        hasGpsFix = true
        advanceStepIfNeeded(lat, lon)
    }

    fun sendCommand(cmd: NavCommand) {
        BridgeLog.i(LOG_TAG, "NavCommand -> $cmd")
        if (cmd is NavCommand.SetStyle) {
            _mapStyle.value = cmd.style
        } else if (cmd is NavCommand.ClearRoute) {
            _activeRoute.value = null
            _navStatusText.value = "Navigation ended"
        }
        _commands.tryEmit(cmd)
    }

    fun setActiveRoute(route: ActiveRoute?) {
        _activeRoute.value = route
        _navStatusText.value = if (route != null) {
            "${route.destinationName} • ${String.format(Locale.US, "%.1f km", route.totalDistanceKm)} • ${route.totalDurationMin} min (ETA ${route.etaText})"
        } else {
            "Ready"
        }
    }

    fun setStatusText(text: String) {
        _navStatusText.value = text
    }

    fun advanceStepManually() {
        val cur = _activeRoute.value ?: return
        if (cur.steps.isEmpty()) return
        val nextIdx = (cur.currentStepIndex + 1).coerceAtMost(cur.steps.lastIndex)
        _activeRoute.value = cur.copy(
            currentStepIndex = nextIdx,
            distanceToNextStepM = cur.steps[nextIdx].distanceM
        )
    }

    private fun advanceStepIfNeeded(lat: Double, lon: Double) {
        val cur = _activeRoute.value ?: return
        if (cur.steps.isEmpty()) return
        var idx = cur.currentStepIndex.coerceIn(0, cur.steps.lastIndex)
        var distToManeuver = haversineMeters(lat, lon, cur.steps[idx].lat, cur.steps[idx].lon)
        while (idx < cur.steps.lastIndex && distToManeuver < 35.0) {
            idx++
            distToManeuver = haversineMeters(lat, lon, cur.steps[idx].lat, cur.steps[idx].lon)
        }
        val distToDest = haversineMeters(lat, lon, cur.destLat, cur.destLon)
        if (distToDest < 30.0 && idx < cur.steps.lastIndex) {
            idx = cur.steps.lastIndex
            distToManeuver = distToDest
        }
        _activeRoute.value = cur.copy(
            currentStepIndex = idx,
            distanceToNextStepM = distToManeuver
        )
    }

    /**
     * Searches places/addresses near [nearLat],[nearLon] using Photon (Komoot) with automatic
     * Nominatim fallback. Safe to call on a background/IO thread.
     */
    fun searchPlaces(
        query: String,
        nearLat: Double = lastKnownLat,
        nearLon: Double = lastKnownLon,
        limit: Int = 5
    ): List<SearchPlace> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val photonResults = runCatching { searchPhoton(trimmed, nearLat, nearLon, limit) }
            .getOrElse {
                BridgeLog.w(LOG_TAG, "Photon search error: ${it.message}")
                emptyList()
            }
        if (photonResults.isNotEmpty()) return photonResults

        return runCatching { searchNominatim(trimmed, nearLat, nearLon, limit) }
            .getOrElse {
                BridgeLog.w(LOG_TAG, "Nominatim search error: ${it.message}")
                emptyList()
            }
    }

    private fun searchPhoton(query: String, nearLat: Double, nearLon: Double, limit: Int): List<SearchPlace> {
        val enc = URLEncoder.encode(query, "UTF-8")
        val url = "https://photon.komoot.io/api/?q=$enc&lat=$nearLat&lon=$nearLon&limit=$limit"
        val json = JSONObject(httpGet(url))
        val features = json.optJSONArray("features") ?: return emptyList()
        val results = ArrayList<SearchPlace>(features.length())
        for (i in 0 until features.length()) {
            val feat = features.getJSONObject(i)
            val coords = feat.getJSONObject("geometry").getJSONArray("coordinates")
            val lon = coords.getDouble(0)
            val lat = coords.getDouble(1)
            val props = feat.getJSONObject("properties")
            val name = props.optString("name").ifBlank {
                listOf(props.optString("street"), props.optString("housenumber"))
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
            }.ifBlank { query }
            val subtitle = listOf(
                props.optString("street"),
                props.optString("city"),
                props.optString("country")
            ).filter { it.isNotBlank() && it != name }.distinct().joinToString(", ")
            val distKm = haversineMeters(nearLat, nearLon, lat, lon) / 1000.0
            results.add(SearchPlace(name, subtitle.ifBlank { String.format(Locale.US, "%.4f, %.4f", lat, lon) }, lat, lon, distKm))
        }
        return results
    }

    private fun searchNominatim(query: String, nearLat: Double, nearLon: Double, limit: Int): List<SearchPlace> {
        val enc = URLEncoder.encode(query, "UTF-8")
        val delta = 0.25
        val viewbox = "${nearLon - delta},${nearLat + delta},${nearLon + delta},${nearLat - delta}"
        val url = "https://nominatim.openstreetmap.org/search?format=json&limit=$limit&viewbox=$viewbox&q=$enc"
        val arr = JSONArray(httpGet(url))
        val results = ArrayList<SearchPlace>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val lat = obj.getDouble("lat")
            val lon = obj.getDouble("lon")
            val display = obj.optString("display_name")
            val name = obj.optString("name").ifBlank { display.substringBefore(",").trim() }.ifBlank { query }
            val sub = display.substringAfter(",", "").trim().take(70)
            val distKm = haversineMeters(nearLat, nearLon, lat, lon) / 1000.0
            results.add(SearchPlace(name, sub.ifBlank { display.take(60) }, lat, lon, distKm))
        }
        return results
    }

    /**
     * Calculates a real driving route with turn-by-turn steps via OSRM.
     */
    fun fetchTurnByTurnRoute(
        originLat: Double,
        originLon: Double,
        destLat: Double,
        destLon: Double,
        destName: String
    ): ActiveRoute? {
        val url = "https://router.project-osrm.org/route/v1/driving/$originLon,$originLat;$destLon,$destLat?overview=full&geometries=geojson&steps=true"
        val root = JSONObject(httpGet(url))
        val routes = root.optJSONArray("routes") ?: return null
        if (routes.length() == 0) return null
        val r0 = routes.getJSONObject(0)

        val distKm = r0.optDouble("distance", 0.0) / 1000.0
        val durSec = r0.optDouble("duration", 0.0)
        val durMin = (durSec / 60.0).toInt().coerceAtLeast(1)
        val etaMs = System.currentTimeMillis() + (durSec * 1000.0).toLong()
        val etaText = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(etaMs))

        val coords = r0.getJSONObject("geometry").getJSONArray("coordinates")
        val polyline = ArrayList<Pair<Double, Double>>(coords.length())
        for (i in 0 until coords.length()) {
            val c = coords.getJSONArray(i)
            polyline.add(c.getDouble(1) to c.getDouble(0))
        }

        val steps = ArrayList<NavStep>()
        val legs = r0.optJSONArray("legs")
        if (legs != null && legs.length() > 0) {
            val rawSteps = legs.getJSONObject(0).optJSONArray("steps")
            if (rawSteps != null) {
                for (i in 0 until rawSteps.length()) {
                    val s = rawSteps.getJSONObject(i)
                    val maneuver = s.optJSONObject("maneuver") ?: continue
                    val type = maneuver.optString("type", "continue")
                    val modifier = maneuver.optString("modifier", "")
                    val road = s.optString("name", "").trim()
                    val stepDist = s.optDouble("distance", 0.0)
                    val loc = maneuver.optJSONArray("location")
                    val sLon = loc?.optDouble(0, destLon) ?: destLon
                    val sLat = loc?.optDouble(1, destLat) ?: destLat
                    val (arrow, text) = formatManeuver(type, modifier, road, destName)
                    steps.add(NavStep(text, arrow, road, stepDist, sLat, sLon))
                }
            }
        }
        // Start on the first meaningful turn (step 1 if step 0 is "depart" and there are more steps)
        val initialIdx = if (steps.size > 1) 1 else 0
        val initialDist = steps.getOrNull(0)?.distanceM ?: (distKm * 1000.0)

        return ActiveRoute(
            destinationName = destName,
            destLat = destLat,
            destLon = destLon,
            totalDistanceKm = distKm,
            totalDurationMin = durMin,
            etaText = etaText,
            polyline = polyline,
            steps = steps,
            currentStepIndex = initialIdx,
            distanceToNextStepM = initialDist
        )
    }

    private fun formatManeuver(type: String, modifier: String, road: String, destName: String): Pair<String, String> {
        val onto = if (road.isNotBlank()) " onto $road" else ""
        return when (type) {
            "depart" -> "↑" to if (road.isNotBlank()) "Head onto $road" else "Start driving"
            "arrive" -> "🏁" to "Arrive at $destName"
            "roundabout", "rotary" -> "↻" to "Enter roundabout$onto"
            "merge" -> "⤢" to "Merge$onto"
            "on ramp", "off ramp" -> "↱" to "Take ramp$onto"
            "fork" -> {
                val arrow = if (modifier.contains("left")) "↰" else "↱"
                arrow to "Keep ${modifier.ifBlank { "right" }}$onto"
            }
            else -> when {
                modifier.contains("uturn") -> "↺" to "Make a U-turn$onto"
                modifier.contains("sharp left") -> "↲" to "Sharp left$onto"
                modifier.contains("slight left") -> "↖" to "Slight left$onto"
                modifier.contains("left") -> "↰" to "Turn left$onto"
                modifier.contains("sharp right") -> "↳" to "Sharp right$onto"
                modifier.contains("slight right") -> "↗" to "Slight right$onto"
                modifier.contains("right") -> "↱" to "Turn right$onto"
                else -> "↑" to if (road.isNotBlank()) "Continue on $road" else "Continue straight"
            }
        }
    }

    fun formatDistance(meters: Double): String {
        return when {
            meters >= 1000.0 -> String.format(Locale.US, "%.1f km", meters / 1000.0)
            meters >= 100.0 -> "${((meters / 10.0).toInt() * 10)} m"
            else -> "${meters.toInt().coerceAtLeast(10)} m"
        }
    }

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }

    private fun httpGet(urlStr: String): String {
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
}
