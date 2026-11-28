package com.example.boundarychecker

import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** One low-level NOTAM relevant to a drone flight near the map centre. */
data class Notam(
    val id: String,
    val series: String,
    val number: String,
    val year: String,
    val latitude: Double,
    val longitude: Double,
    val radiusNm: Double,
    val lowerFl: Int?,
    val upperFl: Int?,
    val startMillis: Long,
    val endMillis: Long,
    val itemE: String,
    val itemA: String?,
    val distanceMetres: Double = 0.0
)

data class NotamLoadResult(
    val notams: List<Notam> = emptyList(),
    val error: String? = null
)

/**
 * On-demand live UK NOTAM lookup from the NATS "Full UK PIB - XML format"
 * feed. The raw XML is cached in memory for ten minutes; filtering is done
 * per map centre (25 km, low level, active now or within the next 24 hours).
 */
class NotamRepository {

    @Volatile
    private var cachedXml: ByteArray? = null

    @Volatile
    private var cachedXmlAtMillis: Long = 0L

    @Volatile
    private var cachedUrl: String? = null

    suspend fun loadNotams(
        centreLat: Double,
        centreLon: Double,
        force: Boolean = false
    ): NotamLoadResult = withContext(Dispatchers.IO) {
        try {
            val xml = loadPibXml(force)
            val now = System.currentTimeMillis()
            val nextDay = now + 24 * 60 * 60 * 1000L
            // The PIB repeats a NOTAM under each affected aerodrome/section.
            val relevant = parse(xml).distinctBy { it.id }.mapNotNull { notam ->
                val lowerFl = notam.lowerFl ?: return@mapNotNull null
                if (lowerFl * 100 > MAX_LOWER_FT) return@mapNotNull null
                if (notam.startMillis > nextDay) return@mapNotNull null
                if (notam.endMillis < now) return@mapNotNull null
                val distance = distanceMetres(
                    centreLat, centreLon, notam.latitude, notam.longitude
                )
                if (distance > RADIUS_METRES) return@mapNotNull null
                notam.copy(distanceMetres = distance)
            }.sortedBy { it.distanceMetres }
            NotamLoadResult(relevant)
        } catch (e: Exception) {
            e.printStackTrace()
            NotamLoadResult(error = e.message ?: "NOTAM feed unavailable")
        }
    }

    // ------------------------------------------------------------------
    // Download and discovery
    // ------------------------------------------------------------------
    private fun loadPibXml(force: Boolean): ByteArray {
        val existing = cachedXml
        if (!force && existing != null &&
            System.currentTimeMillis() - cachedXmlAtMillis < CACHE_MILLIS
        ) {
            return existing
        }

        val candidates = LinkedHashSet<String>()
        cachedUrl?.let { candidates.add(it) }
        candidates.addAll(discoverUrls())
        candidates.add(FALLBACK_PIB_URL)

        var lastError: Exception? = null
        for (url in candidates) {
            try {
                val bytes = httpGetBytes(url)
                val head = String(
                    bytes.copyOf(minOf(bytes.size, 128)), Charsets.UTF_8
                )
                if (!head.contains("<?xml") && !head.contains("<Pib")) {
                    throw IOException("Not an XML PIB")
                }
                cachedXml = bytes
                cachedXmlAtMillis = System.currentTimeMillis()
                cachedUrl = url
                return bytes
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IOException("Could not download the UK PIB XML")
    }

    private fun discoverUrls(): List<String> {
        val found = LinkedHashSet<String>()
        for (page in DISCOVERY_PAGES) {
            try {
                val html = httpGetText(page)
                for (match in XML_HREF.findAll(html)) {
                    val href = match.groupValues[1].replace("&amp;", "&")
                    if (!href.contains("pib", ignoreCase = true)) continue
                    try {
                        found.add(URI(page).resolve(href).toString())
                    } catch (e: Exception) {
                        // Ignore malformed links and keep looking.
                    }
                }
            } catch (e: Exception) {
                // Page unavailable: fall through to the direct feed.
            }
        }
        return found.toList()
    }

    private fun httpGetBytes(url: String): ByteArray {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 35_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/xml,text/xml,*/*")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("HTTP $code for PIB")
            return connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
    }

    private fun httpGetText(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "text/html,application/xhtml+xml")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    // ------------------------------------------------------------------
    // XML parsing
    // ------------------------------------------------------------------
    private fun parse(xml: ByteArray): List<Notam> {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(ByteArrayInputStream(xml), null)

        val result = ArrayList<Notam>()
        val values = HashMap<String, String>()
        var inNotam = false
        var currentTag: String? = null
        var event = parser.eventType

        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val name = parser.name
                    if (name == "Notam") {
                        inNotam = true
                        currentTag = null
                        values.clear()
                    } else if (inNotam) {
                        currentTag = name
                    }
                }

                XmlPullParser.TEXT -> {
                    val tag = currentTag
                    if (inNotam && tag != null) {
                        values[tag] = (values[tag] ?: "") + (parser.text ?: "")
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (inNotam && parser.name == "Notam") {
                        buildNotam(values)?.let(result::add)
                        inNotam = false
                    }
                    currentTag = null
                }
            }
            event = parser.next()
        }
        return result
    }

    private fun buildNotam(values: Map<String, String>): Notam? {
        val coordinates = values["Coordinates"]?.trim().orEmpty()
        val latLon = parseCoordinates(coordinates) ?: return null
        val start = parseValidity(values["StartValidity"]) ?: return null
        val end = parseValidity(values["EndValidity"]) ?: return null
        if (end < start) return null

        val series = values["Series"]?.trim().orEmpty()
        val number = values["Number"]?.trim().orEmpty()
        val year = values["Year"]?.trim().orEmpty()
        val id = if (year.isBlank()) "$series$number" else "$series$number/$year"

        return Notam(
            id = id,
            series = series,
            number = number,
            year = year,
            latitude = latLon.first,
            longitude = latLon.second,
            radiusNm = values["Radius"]?.trim()?.toDoubleOrNull() ?: 0.0,
            lowerFl = parseFlightLevel(values["Lower"]),
            upperFl = parseFlightLevel(values["Upper"]),
            startMillis = start,
            endMillis = end,
            itemE = values["ItemE"]?.trim().orEmpty(),
            itemA = values["ItemA"]?.trim()
        )
    }

    private fun parseCoordinates(raw: String): Pair<Double, Double>? {
        val match = COORDINATE_PATTERN.matchEntire(raw.uppercase(Locale.UK).trim())
            ?: return null
        val latDegrees = match.groupValues[1].toIntOrNull() ?: return null
        val latMinutes = match.groupValues[2].toIntOrNull() ?: return null
        val latSeconds = match.groupValues[3].toIntOrNull() ?: 0
        val lonDegrees = match.groupValues[5].toIntOrNull() ?: return null
        val lonMinutes = match.groupValues[6].toIntOrNull() ?: return null
        val lonSeconds = match.groupValues[7].toIntOrNull() ?: 0
        var latitude = latDegrees + latMinutes / 60.0 + latSeconds / 3600.0
        var longitude = lonDegrees + lonMinutes / 60.0 + lonSeconds / 3600.0
        if (match.groupValues[4] == "S") latitude = -latitude
        if (match.groupValues[8] == "W") longitude = -longitude
        if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
        return latitude to longitude
    }

    private fun parseValidity(raw: String?): Long? {
        val value = raw?.trim()?.takeIf { it.length >= 10 } ?: return null
        return try {
            val format = SimpleDateFormat("yyMMddHHmm", Locale.UK).apply {
                timeZone = TimeZone.getTimeZone("UTC")
                isLenient = false
            }
            format.parse(value.take(10))?.time
        } catch (e: Exception) {
            null
        }
    }

    private fun parseFlightLevel(raw: String?): Int? {
        val value = raw?.trim()?.uppercase(Locale.UK) ?: return null
        if (value.isEmpty()) return null
        return when (value) {
            "SFC", "GND", "000" -> 0
            "UNL", "UNLTD" -> 999
            else -> value.toIntOrNull()
        }
    }

    companion object {
        private const val CACHE_MILLIS = 10 * 60 * 1000L
        private const val MAX_LOWER_FT = 2_000
        private const val RADIUS_METRES = 25_000.0
        private const val USER_AGENT = "BoundaryCheckerAndroid/1.0"

        private const val DISCOVERY_PAGE =
            "https://www.nats.aero/do-it-online/pre-flight-information-bulletins/"
        private const val FALLBACK_PAGE =
            "https://nats-uk.ead-it.com/cms-nats/opencms/en/Briefing/contingency-pibs/"
        private const val FALLBACK_PIB_URL =
            "https://pibs.nats.co.uk/operational/pibs/PIB.xml"

        private val DISCOVERY_PAGES = listOf(DISCOVERY_PAGE, FALLBACK_PAGE)

        private val XML_HREF = Regex(
            """href\s*=\s*["']([^"']+\.xml(?:\?[^"']*)?)["']""",
            RegexOption.IGNORE_CASE
        )

        private val COORDINATE_PATTERN = Regex(
            """^(\d{2})(\d{2})(\d{2})?([NS])\s*(\d{3})(\d{2})(\d{2})?([EW])$"""
        )

        private val FLIGHT_LEVEL_ABBREVIATIONS = linkedMapOf(
            "WI" to "within",
            "OPR" to "operating",
            "ACFT" to "aircraft",
            "BTN" to "between",
            "HGT" to "height",
            "AGL" to "above ground level",
            "AMSL" to "above mean sea level",
            "PSN" to "position",
            "LIT" to "lighted",
            "THR" to "threshold",
            "RWY" to "runway",
            "TEMPO" to "temporarily",
            "PERM" to "permanent",
            "AVBL" to "available",
            "CTC" to "contact",
            "FREQ" to "frequency",
            "U/S" to "unserviceable",
            "EXC" to "except",
            "RMK" to "remark"
        )

        /** Collapses the PIB line breaks and expands common NOTAM shorthand. */
        fun decodeItemE(raw: String): String {
            var text = raw.replace(Regex("\\s+"), " ").trim()
            for ((abbreviation, expansion) in FLIGHT_LEVEL_ABBREVIATIONS) {
                text = text.replace(
                    Regex("\\b${Regex.escape(abbreviation)}\\b"), expansion
                )
            }
            return text
        }

        fun formatUtc(millis: Long): String {
            val format = SimpleDateFormat("dd MMM HH:mm", Locale.UK).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return format.format(Date(millis)) + "Z"
        }

        fun distanceMetres(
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
