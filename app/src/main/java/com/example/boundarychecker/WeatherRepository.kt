package com.example.boundarychecker

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Surface and low-altitude wind plus daylight times for a map centre.
 * Values in mph, times already in Europe/London local time.
 */
data class WeatherSnapshot(
    val wind10Mph: Double,
    val gustMph: Double,
    val windDirectionDeg: Int,
    val wind80Mph: Double?,
    val wind120Mph: Double?,
    val rainProbability: Int?,
    val sunrise: String?,
    val sunset: String?,
    val currentTimeIso: String,
    val fetchedAtMillis: Long,
    val latitude: Double,
    val longitude: Double
) {
    val compassDirection: String
        get() = WeatherRepository.compassPoint(windDirectionDeg)

    val maxWindMph: Double
        get() = maxOf(gustMph, wind80Mph ?: 0.0)

    /** Green under 18 mph, amber 18-25 mph, red above 25 mph. */
    fun riskColor(): Int = when {
        maxWindMph > 25.0 -> 0xFFEF5350.toInt()
        maxWindMph >= 18.0 -> 0xFFFFB300.toInt()
        else -> 0xFF00E676.toInt()
    }
}

/**
 * Keyless Open-Meteo client. Results are cached in memory for ten minutes,
 * and invalidated early when the map centre moves more than five kilometres.
 */
class WeatherRepository {

    private data class Cached(val snapshot: WeatherSnapshot, val atElapsed: Long)

    @Volatile
    private var cached: Cached? = null

    suspend fun getWeather(
        lat: Double,
        lon: Double,
        force: Boolean = false
    ): WeatherSnapshot? = withContext(Dispatchers.IO) {
        val current = cached
        if (!force && current != null &&
            SystemClock.elapsedRealtime() - current.atElapsed < CACHE_MILLIS &&
            distanceMetres(
                current.snapshot.latitude, current.snapshot.longitude, lat, lon
            ) <= MAX_CACHE_DRIFT_METRES
        ) {
            return@withContext current.snapshot
        }

        try {
            val snapshot = fetch(lat, lon)
            cached = Cached(snapshot, SystemClock.elapsedRealtime())
            snapshot
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun fetch(lat: Double, lon: Double): WeatherSnapshot {
        val url = URL(
            "https://api.open-meteo.com/v1/forecast" +
                "?latitude=$lat&longitude=$lon" +
                "&current=wind_speed_10m,wind_gusts_10m,wind_direction_10m," +
                "precipitation_probability" +
                "&hourly=wind_speed_80m,wind_speed_120m" +
                "&daily=sunrise,sunset" +
                "&wind_speed_unit=mph&timezone=Europe%2FLondon&forecast_days=1"
        )
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IOException("Open-Meteo HTTP $code")
            return parse(body, lat, lon)
        } finally {
            connection.disconnect()
        }
    }

    private fun parse(body: String, lat: Double, lon: Double): WeatherSnapshot {
        val root = JSONObject(body)
        val current = root.getJSONObject("current")
        val currentTime = current.optString("time", "")

        val hourly = root.optJSONObject("hourly")
        val times = hourly?.optJSONArray("time")
        val wind80 = hourly?.optJSONArray("wind_speed_80m")
        val wind120 = hourly?.optJSONArray("wind_speed_120m")

        // Open-Meteo's current block is quarter-hourly, while the hourly
        // arrays are on the hour: match the YYYY-MM-DDTHH prefix.
        var hourIndex = -1
        if (times != null) {
            val hourPrefix = currentTime.take(13)
            for (i in 0 until times.length()) {
                if (times.optString(i).startsWith(hourPrefix)) {
                    hourIndex = i
                    break
                }
            }
        }
        if (hourIndex < 0) hourIndex = 0

        val daily = root.optJSONObject("daily")
        val wind10 = current.optDouble("wind_speed_10m", 0.0)
        val gust = current.optDouble("wind_gusts_10m", 0.0)
        val rain = current.optInt("precipitation_probability", -1).takeIf { it >= 0 }

        return WeatherSnapshot(
            wind10Mph = if (wind10.isFinite()) wind10 else 0.0,
            gustMph = if (gust.isFinite()) gust else 0.0,
            windDirectionDeg = current.optInt("wind_direction_10m", 0),
            wind80Mph = arrayValue(wind80, hourIndex),
            wind120Mph = arrayValue(wind120, hourIndex),
            rainProbability = rain,
            sunrise = daily?.optJSONArray("sunrise")?.optString(0)?.let { localTime(it) },
            sunset = daily?.optJSONArray("sunset")?.optString(0)?.let { localTime(it) },
            currentTimeIso = currentTime,
            fetchedAtMillis = System.currentTimeMillis(),
            latitude = lat,
            longitude = lon
        )
    }

    private fun arrayValue(array: JSONArray?, index: Int): Double? {
        if (array == null || index !in 0 until array.length() || array.isNull(index)) {
            return null
        }
        val value = array.optDouble(index, Double.NaN)
        return if (value.isFinite()) value else null
    }

    /** "2026-11-27T15:50" -> "15:50". */
    private fun localTime(iso: String): String? =
        iso.substringAfter('T', "").take(5).takeIf { it.length == 5 }

    companion object {
        private const val CACHE_MILLIS = 10 * 60 * 1000L
        private const val MAX_CACHE_DRIFT_METRES = 5_000.0
        private const val USER_AGENT = "BoundaryCheckerAndroid/1.0"

        fun compassPoint(degrees: Int): String {
            val points = arrayOf(
                "N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE",
                "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW"
            )
            val normalised = ((degrees % 360) + 360) % 360
            val index = (normalised / 22.5).roundToInt() % 16
            return points[index]
        }

        private fun distanceMetres(
            lat1: Double,
            lon1: Double,
            lat2: Double,
            lon2: Double
        ): Double {
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2) * sin(dLat / 2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLon / 2) * sin(dLon / 2)
            return 2 * 6_371_000.0 * asin(sqrt(a.coerceIn(0.0, 1.0)))
        }
    }
}
