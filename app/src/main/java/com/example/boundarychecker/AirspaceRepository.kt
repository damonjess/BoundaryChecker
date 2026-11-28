package com.example.boundarychecker

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.locationtech.jts.geom.Coordinate
import org.locationtech.jts.geom.Geometry
import org.locationtech.jts.geom.GeometryFactory
import org.locationtech.jts.geom.LineString
import org.locationtech.jts.geom.MultiPolygon
import org.locationtech.jts.geom.Point
import org.locationtech.jts.geom.Polygon
import org.locationtech.jts.io.WKBReader
import org.locationtech.jts.operation.distance.DistanceOp
import java.io.File
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * One airspace zone that either contains the point or is the nearest
 * FRZ/prohibited/restricted zone within the warning radius.
 *
 * [distanceMetres] is 0.0 when the point is inside the zone.
 */
data class AirspaceZoneHit(
    val code: String?,
    val name: String,
    val zoneType: String,
    val lowerLimit: String?,
    val upperLimit: String?,
    val details: String?,
    val source: String,
    val distanceMetres: Double = 0.0
)

/**
 * Result of an airspace check: every zone containing the point (most serious
 * first) plus, when the point is clear, the nearest warning zone within
 * [AirspaceRepository.WARNING_RADIUS_METRES].
 */
data class AirspaceCheckResult(
    val activeZones: List<AirspaceZoneHit> = emptyList(),
    val nearestWarningZone: AirspaceZoneHit? = null,
    val nearestDistanceMetres: Double? = null,
    val datasetDate: String? = null
)

/**
 * Read-only repository over airspace_zones.db, which holds the NATS UK UAS
 * Flight Restriction Zones and low-level OpenAIP UK airspace.
 *
 * The database ships as an asset and is copied once into the app's databases
 * directory (or re-copied when the asset changes). Lookups use a portable
 * 0.05 degree grid table instead of SQLite R-Tree, because Android's bundled
 * SQLite often omits the R-Tree module.
 */
class AirspaceRepository {

    @Volatile
    private var database: SQLiteDatabase? = null

    @Volatile
    var datasetDate: String? = null
        private set

    private val lock = Any()

    val isReady: Boolean
        get() = database != null

    /** Copies the asset if missing or changed and opens the DB read-only. */
    suspend fun prepare(context: Context): Boolean = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (database != null) return@withContext true
            try {
                val target = context.getDatabasePath(DB_NAME)
                val assetLength = try {
                    context.assets.openFd(ASSET_NAME).use { it.length }
                } catch (e: Exception) {
                    -1L
                }
                val needsCopy = !target.exists() ||
                    (assetLength > 0 && target.length() != assetLength)

                if (needsCopy) {
                    target.parentFile?.mkdirs()
                    val temp = File(target.parentFile, "$DB_NAME.copy")
                    context.assets.open(ASSET_NAME).use { input ->
                        temp.outputStream().use { output -> input.copyTo(output) }
                    }
                    if (target.exists()) target.delete()
                    if (!temp.renameTo(target)) {
                        temp.copyTo(target, overwrite = true)
                        temp.delete()
                    }
                }

                val db = SQLiteDatabase.openDatabase(
                    target.path,
                    null,
                    SQLiteDatabase.OPEN_READONLY
                )
                database = db
                datasetDate = readMeta(db, "built_utc")
                true
            } catch (e: Exception) {
                e.printStackTrace()
                database = null
                false
            }
        }
    }

    private fun readMeta(db: SQLiteDatabase, key: String): String? = try {
        db.rawQuery("SELECT value FROM meta WHERE key = ?", arrayOf(key)).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Returns every zone containing the point (frz > prohibited > restricted >
     * danger > atz_ctr) and, when clear of all zones, the nearest FRZ /
     * prohibited / restricted zone edge within [WARNING_RADIUS_METRES].
     */
    suspend fun checkAirspace(lat: Double, lon: Double): AirspaceCheckResult =
        withContext(Dispatchers.IO) {
            val db = database ?: return@withContext AirspaceCheckResult(datasetDate = datasetDate)
            val date = datasetDate ?: readMeta(db, "built_utc")

            val gx = floor(lon / GRID_CELL).toInt()
            val gy = floor(lat / GRID_CELL).toInt()
            val point = GEOMETRY_FACTORY.createPoint(Coordinate(lon, lat))
            val reader = WKBReader()

            val inside = ArrayList<AirspaceZoneHit>()
            var nearest: AirspaceZoneHit? = null
            var nearestDistance = Double.MAX_VALUE

            db.rawQuery(
                """
                SELECT z.code, z.name, z.zone_type, z.lower_limit, z.upper_limit,
                       z.details, z.source, z.wkb
                FROM airspace_zones z
                JOIN (
                    SELECT DISTINCT zone_id FROM airspace_grid
                    WHERE gx BETWEEN ? AND ? AND gy BETWEEN ? AND ?
                ) g ON g.zone_id = z.id
                """.trimIndent(),
                arrayOf(
                    (gx - 1).toString(), (gx + 1).toString(),
                    (gy - 1).toString(), (gy + 1).toString()
                )
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val blob = cursor.getBlob(7) ?: continue
                    val geometry = try {
                        reader.read(blob)
                    } catch (e: Exception) {
                        continue
                    }
                    val zoneType = cursor.getString(2) ?: ""
                    val hit = AirspaceZoneHit(
                        code = cursor.getString(0),
                        name = cursor.getString(1) ?: "Unnamed zone",
                        zoneType = zoneType,
                        lowerLimit = cursor.getString(3),
                        upperLimit = cursor.getString(4),
                        details = cursor.getString(5),
                        source = cursor.getString(6) ?: "unknown"
                    )

                    val contains = try {
                        geometry.contains(point)
                    } catch (e: Exception) {
                        false
                    }
                    if (contains) {
                        inside.add(hit)
                        continue
                    }

                    if (zoneType !in WARNING_TYPES) continue
                    val distance = distanceMetres(geometry, point, lat)
                    if (distance < nearestDistance) {
                        nearestDistance = distance
                        nearest = hit.copy(distanceMetres = distance)
                    }
                }
            }

            if (inside.isNotEmpty()) {
                inside.sortWith(
                    compareBy(
                        { severity(it.zoneType) },
                        { it.name.lowercase() }
                    )
                )
                return@withContext AirspaceCheckResult(
                    activeZones = inside,
                    datasetDate = date
                )
            }

            val warning = nearest?.takeIf { it.distanceMetres <= WARNING_RADIUS_METRES }
            AirspaceCheckResult(
                activeZones = emptyList(),
                nearestWarningZone = warning,
                nearestDistanceMetres = warning?.distanceMetres,
                datasetDate = date
            )
        }

    /**
     * GeoJSON FeatureCollection of every airspace zone overlapping the given
     * WGS84 bounds, for the map's airspace layers.
     */
    suspend fun getAirspaceInBounds(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        limit: Int = 500
    ): String = withContext(Dispatchers.IO) {
        val db = database ?: return@withContext EMPTY_FEATURE_COLLECTION

        val gxMin = floor(minLon / GRID_CELL).toInt()
        val gxMax = floor(maxLon / GRID_CELL).toInt()
        val gyMin = floor(minLat / GRID_CELL).toInt()
        val gyMax = floor(maxLat / GRID_CELL).toInt()

        val reader = WKBReader()
        val json = StringBuilder(64 * 1024)
        json.append("{\"type\":\"FeatureCollection\",\"features\":[")
        var first = true

        db.rawQuery(
            """
            SELECT z.zone_type, z.name, z.code, z.lower_limit, z.upper_limit, z.wkb
            FROM airspace_zones z
            JOIN (
                SELECT DISTINCT zone_id FROM airspace_grid
                WHERE gx BETWEEN ? AND ? AND gy BETWEEN ? AND ?
            ) g ON g.zone_id = z.id
            WHERE z.max_lat >= ? AND z.min_lat <= ?
              AND z.max_lon >= ? AND z.min_lon <= ?
            LIMIT ?
            """.trimIndent(),
            arrayOf(
                gxMin.toString(), gxMax.toString(),
                gyMin.toString(), gyMax.toString(),
                minLat.toString(), maxLat.toString(),
                minLon.toString(), maxLon.toString(),
                limit.toString()
            )
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val blob = cursor.getBlob(5) ?: continue
                val geometry = try {
                    reader.read(blob)
                } catch (e: Exception) {
                    continue
                }
                if (!first) json.append(',')
                first = false
                json.append("{\"type\":\"Feature\",\"properties\":{\"zone_type\":\"")
                    .append(escapeJson(cursor.getString(0) ?: ""))
                    .append("\",\"name\":\"")
                    .append(escapeJson(cursor.getString(1) ?: ""))
                    .append("\",\"code\":\"")
                    .append(escapeJson(cursor.getString(2) ?: ""))
                    .append("\",\"lower_limit\":\"")
                    .append(escapeJson(cursor.getString(3) ?: ""))
                    .append("\",\"upper_limit\":\"")
                    .append(escapeJson(cursor.getString(4) ?: ""))
                    .append("\"},\"geometry\":")
                appendZoneGeometryJson(json, geometry)
                json.append('}')
            }
        }

        json.append("]}")
        json.toString()
    }

    companion object {
        private const val ASSET_NAME = "airspace_zones.db"
        private const val DB_NAME = "airspace_zones.db"
        private const val GRID_CELL = 0.05
        private const val METRES_PER_DEGREE_LAT = 111_320.0
        const val WARNING_RADIUS_METRES = 500.0

        private val WARNING_TYPES = setOf("frz", "prohibited", "restricted")

        const val EMPTY_FEATURE_COLLECTION = "{\"type\":\"FeatureCollection\",\"features\":[]}"

        private val GEOMETRY_FACTORY = GeometryFactory()

        /** Lower rank is more serious, matching the airspace banner priority. */
        fun severity(zoneType: String): Int = when (zoneType) {
            "frz" -> 0
            "prohibited" -> 1
            "restricted" -> 2
            "danger" -> 3
            "atz_ctr" -> 4
            else -> 5
        }

        /** Metric distance from a point to a polygon (0 when inside). */
        private fun distanceMetres(geometry: Geometry, point: Point, lat: Double): Double {
            val nearest = try {
                DistanceOp.nearestPoints(geometry, point)
            } catch (e: Exception) {
                null
            } ?: return Double.MAX_VALUE
            if (nearest.size < 2) return Double.MAX_VALUE
            val nearestPoint = nearest[0]
            val dx = (nearestPoint.x - point.x) * METRES_PER_DEGREE_LAT *
                cos(Math.toRadians(lat))
            val dy = (nearestPoint.y - point.y) * METRES_PER_DEGREE_LAT
            return sqrt(dx * dx + dy * dy)
        }

        private fun escapeJson(value: String): String =
            value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "")
    }
}

// ---------------------------------------------------------------------------
// Polygon GeoJSON serialisation
// ---------------------------------------------------------------------------
private fun appendZoneGeometryJson(json: StringBuilder, geometry: Geometry) {
    when (geometry) {
        is Polygon -> {
            json.append("{\"type\":\"Polygon\",\"coordinates\":")
            appendZonePolygonJson(json, geometry)
            json.append('}')
        }
        is MultiPolygon -> {
            json.append("{\"type\":\"MultiPolygon\",\"coordinates\":[")
            for (i in 0 until geometry.numGeometries) {
                if (i > 0) json.append(',')
                appendZonePolygonJson(json, geometry.getGeometryN(i) as Polygon)
            }
            json.append("]}")
        }
        else -> json.append("null")
    }
}

private fun appendZonePolygonJson(json: StringBuilder, polygon: Polygon) {
    json.append('[')
    appendZoneRingJson(json, polygon.exteriorRing)
    for (i in 0 until polygon.numInteriorRing) {
        json.append(',')
        appendZoneRingJson(json, polygon.getInteriorRingN(i))
    }
    json.append(']')
}

private fun appendZoneRingJson(json: StringBuilder, ring: LineString?) {
    if (ring == null) {
        json.append("[]")
        return
    }
    json.append('[')
    for (i in 0 until ring.numPoints) {
        if (i > 0) json.append(',')
        val coordinate = ring.getCoordinateN(i)
        json.append('[').append(coordinate.x).append(',').append(coordinate.y).append(']')
    }
    json.append(']')
}
