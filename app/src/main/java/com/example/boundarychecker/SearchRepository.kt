package com.example.boundarychecker

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** A single geocoding hit: a postcode or a place/street from Nominatim. */
data class SearchResult(
    val label: String,
    val lat: Double,
    val lon: Double
)

/**
 * UK postcode and place lookup with no API keys.
 *
 * Postcodes go to postcodes.io; everything else goes to OpenStreetMap
 * Nominatim (GB only, max five hits). Both calls run on [Dispatchers.IO].
 */
class SearchRepository {

    private val postcodePattern = Regex(
        "^[A-Z]{1,2}\\d[A-Z\\d]?\\s*\\d[A-Z]{2}$",
        RegexOption.IGNORE_CASE
    )

    suspend fun search(query: String): List<SearchResult> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()

        if (postcodePattern.matches(trimmed)) {
            val postcodeHits = searchPostcode(trimmed)
            if (postcodeHits.isNotEmpty()) return@withContext postcodeHits
            // Unknown postcodes fall through to Nominatim.
        }
        searchNominatim(trimmed)
    }

    private fun searchPostcode(postcode: String): List<SearchResult> {
        val compact = postcode.uppercase().replace(" ", "")
        val encoded = URLEncoder.encode(compact, "UTF-8")
        val body = httpGet("https://api.postcodes.io/postcodes/$encoded") ?: return emptyList()
        return try {
            val root = JSONObject(body)
            if (root.optInt("status", 200) != 200) return emptyList()
            val result = root.optJSONObject("result") ?: return emptyList()
            val lat = result.optDouble("latitude", Double.NaN)
            val lon = result.optDouble("longitude", Double.NaN)
            if (lat.isNaN() || lon.isNaN()) return emptyList()

            val label = buildString {
                append(result.optString("postcode").ifBlank { postcode.uppercase() })
                val district = result.optString("admin_district")
                val region = result.optString("region")
                when {
                    district.isNotBlank() -> append(" — ").append(district)
                    region.isNotBlank() -> append(" — ").append(region)
                }
            }
            listOf(SearchResult(label, lat, lon))
        } catch (e: Exception) {
            Log.w(TAG, "postcodes.io parse failed: ${e.message}")
            emptyList()
        }
    }

    private fun searchNominatim(query: String): List<SearchResult> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://nominatim.openstreetmap.org/search" +
            "?q=$encoded&countrycodes=gb&format=json&limit=5"
        val body = httpGet(url) ?: return emptyList()
        return try {
            val array = JSONArray(body)
            val results = ArrayList<SearchResult>(array.length())
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val lat = item.optString("lat").toDoubleOrNull() ?: continue
                val lon = item.optString("lon").toDoubleOrNull() ?: continue
                val label = item.optString("display_name").ifBlank { "Result ${i + 1}" }
                results.add(SearchResult(label, lat, lon))
            }
            results
        } catch (e: Exception) {
            Log.w(TAG, "Nominatim parse failed: ${e.message}")
            emptyList()
        }
    }

    private fun httpGet(url: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 20_000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Accept-Language", "en-GB,en;q=0.9")
            }
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            Log.w(TAG, "Search request failed: ${e.message}")
            null
        } finally {
            connection?.disconnect()
        }
    }

    companion object {
        private const val TAG = "SearchRepository"
        private const val USER_AGENT = "BoundaryCheckerAndroid/1.0"
    }
}
