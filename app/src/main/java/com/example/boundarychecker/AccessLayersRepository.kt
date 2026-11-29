package com.example.boundarychecker

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.locationtech.jts.geom.Coordinate
import org.locationtech.jts.geom.Geometry
import org.locationtech.jts.geom.GeometryFactory
import org.locationtech.jts.geom.LineString
import org.locationtech.jts.geom.LinearRing
import org.locationtech.jts.geom.MultiLineString
import org.locationtech.jts.geom.MultiPolygon
import org.locationtech.jts.geom.Point
import org.locationtech.jts.geom.Polygon
import org.locationtech.jts.io.WKBReader
import org.locationtech.jts.operation.distance.DistanceOp
import java.io.File
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sqrt

/** Nearest Public Right of Way. */
data class ProwHit(
    val refName: String?,
    val routeType: String,
    val distanceMetres: Double
)

/** Nearest OSM way carrying an access restriction. */
data class OsmAccessHit(
    val name: String?,
    val category: String,
    val accessTag: String?,
    val highway: String?,
    val distanceMetres: Double
)

/** Nearest road matched to the council's Section 36(6) List of Streets. */
data class AdoptedRoadHit(
    val name: String?,
    val ref: String?,
    val distanceMetres: Double
)

/** Public park / open space containing the checked point. */
data class PublicSpaceHit(
    val name: String?,
    val spaceType: String
)

data class AccessCheckResult(
    val nearestProw: ProwHit? = null,
    /** Closest private / restricted / permissive way, never a public footway. */
    val nearestRestrictedOsm: OsmAccessHit? = null,
    /** Closest ordinary public footway / pavement, tracked separately. */
    val nearestPublicFootway: OsmAccessHit? = null,
    /** Closest council-adopted (publicly maintained) road. */
    val nearestAdoptedRoad: AdoptedRoadHit? = null,
    /** Public park / open space polygon containing the checked point. */
    val insidePublicSpace: PublicSpaceHit? = null
)

/**
 * Read-only repository over access_layers.db, which holds the North
 * Lincolnshire Public Rights of Way network and OSM access-tagged roads/paths.
 * Kept separate from inspire_plots.db so the Land Registry data is untouched.
 */
class AccessLayersRepository {

    @Volatile
    private var database: SQLiteDatabase? = null

    private val lock = Any()

    val isReady: Boolean
        get() = database != null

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
                // Re-copy on a changed asset (length) and on every asset bump,
                // so an updated access_layers.db always replaces the old copy.
                val metadata = context.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)
                val installedVersion = metadata.getInt(KEY_ASSET_VERSION, 0)
                val needsCopy = !target.exists() ||
                    (assetLength > 0 && target.length() != assetLength) ||
                    installedVersion != ASSET_VERSION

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
                    metadata.edit().putInt(KEY_ASSET_VERSION, ASSET_VERSION).apply()
                }

                database = SQLiteDatabase.openDatabase(
                    target.path,
                    null,
                    SQLiteDatabase.OPEN_READONLY
                )
                true
            } catch (e: Exception) {
                e.printStackTrace()
                database = null
                false
            }
        }
    }

    /**
     * Returns the closest PROW, the closest restricted OSM way (private /
     * restricted / permissive) and the closest public footway, each within its
     * own radius. A pavement never masks a private-road hit.
     */
    suspend fun checkNearbyAccess(lat: Double, lon: Double): AccessCheckResult =
        withContext(Dispatchers.IO) {
            val db = database ?: return@withContext AccessCheckResult()

            val gx = floor(lon / GRID_CELL).toInt()
            val gy = floor(lat / GRID_CELL).toInt()
            val point = GEOMETRY_FACTORY.createPoint(Coordinate(lon, lat))
            val reader = WKBReader()

            var prow: ProwHit? = null
            var prowDistance = Double.MAX_VALUE
            db.rawQuery(
                """
                SELECT p.ref_name, p.route_type, p.wkb
                FROM prow_routes p
                JOIN prow_grid g ON g.route_id = p.id
                WHERE g.gx BETWEEN ? AND ? AND g.gy BETWEEN ? AND ?
                """.trimIndent(),
                arrayOf(
                    (gx - 1).toString(), (gx + 1).toString(),
                    (gy - 1).toString(), (gy + 1).toString()
                )
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val blob = cursor.getBlob(2) ?: continue
                    val geometry = try {
                        reader.read(blob)
                    } catch (e: Exception) {
                        continue
                    }
                    val distance = distanceMetres(geometry, point, lat)
                    if (distance < prowDistance) {
                        prowDistance = distance
                        prow = ProwHit(
                            refName = cursor.getString(0),
                            routeType = cursor.getString(1) ?: "",
                            distanceMetres = distance
                        )
                    }
                }
            }

            var restrictedOsm: OsmAccessHit? = null
            var restrictedDistance = Double.MAX_VALUE
            var publicFootway: OsmAccessHit? = null
            var footwayDistance = Double.MAX_VALUE
            db.rawQuery(
                """
                SELECT o.name, o.category, o.access_tag, o.highway, o.wkb
                FROM osm_ways o
                JOIN osm_grid g ON g.way_id = o.id
                WHERE g.gx BETWEEN ? AND ? AND g.gy BETWEEN ? AND ?
                """.trimIndent(),
                arrayOf(
                    (gx - 1).toString(), (gx + 1).toString(),
                    (gy - 1).toString(), (gy + 1).toString()
                )
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val blob = cursor.getBlob(4) ?: continue
                    val geometry = try {
                        reader.read(blob)
                    } catch (e: Exception) {
                        continue
                    }
                    val distance = distanceMetres(geometry, point, lat)
                    val category = cursor.getString(1) ?: ""
                    val hit = OsmAccessHit(
                        name = cursor.getString(0),
                        category = category,
                        accessTag = cursor.getString(2),
                        highway = cursor.getString(3),
                        distanceMetres = distance
                    )
                    if (category == CATEGORY_PUBLIC_FOOTWAY) {
                        if (distance < footwayDistance) {
                            footwayDistance = distance
                            publicFootway = hit
                        }
                    } else if (distance < restrictedDistance) {
                        restrictedDistance = distance
                        restrictedOsm = hit
                    }
                }
            }

            // Council List of Streets (adopted / publicly maintained roads)
            var adoptedRoad: AdoptedRoadHit? = null
            var adoptedDistance = Double.MAX_VALUE
            db.rawQuery(
                """
                SELECT a.name, a.ref, a.wkb
                FROM adopted_roads a
                JOIN adopted_roads_grid g ON g.road_id = a.id
                WHERE g.gx BETWEEN ? AND ? AND g.gy BETWEEN ? AND ?
                """.trimIndent(),
                arrayOf(
                    (gx - 1).toString(), (gx + 1).toString(),
                    (gy - 1).toString(), (gy + 1).toString()
                )
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val blob = cursor.getBlob(2) ?: continue
                    val geometry = try {
                        reader.read(blob)
                    } catch (e: Exception) {
                        continue
                    }
                    val distance = distanceMetres(geometry, point, lat)
                    if (distance < adoptedDistance) {
                        adoptedDistance = distance
                        adoptedRoad = AdoptedRoadHit(
                            name = cursor.getString(0),
                            ref = cursor.getString(1),
                            distanceMetres = distance
                        )
                    }
                }
            }

            // Public park / open space containing the point
            var space: PublicSpaceHit? = null
            db.rawQuery(
                """
                SELECT s.name, s.space_type, s.wkb
                FROM public_spaces s
                JOIN public_spaces_grid g ON g.space_id = s.id
                WHERE g.gx = ? AND g.gy = ?
                """.trimIndent(),
                arrayOf(gx.toString(), gy.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val blob = cursor.getBlob(2) ?: continue
                    val geometry = try {
                        reader.read(blob)
                    } catch (e: Exception) {
                        continue
                    }
                    if (geometry.contains(point)) {
                        space = PublicSpaceHit(
                            name = cursor.getString(0),
                            spaceType = cursor.getString(1) ?: "park"
                        )
                        break
                    }
                }
            }

            AccessCheckResult(
                nearestProw = prow?.takeIf { it.distanceMetres <= PROW_RADIUS_METRES },
                nearestRestrictedOsm = restrictedOsm
                    ?.takeIf { it.distanceMetres <= OSM_RADIUS_METRES },
                nearestPublicFootway = publicFootway
                    ?.takeIf { it.distanceMetres <= PUBLIC_FOOTWAY_RADIUS_METRES },
                nearestAdoptedRoad = adoptedRoad
                    ?.takeIf { it.distanceMetres <= ADOPTED_ROAD_RADIUS_METRES },
                insidePublicSpace = space
            )
        }

    /** GeoJSON for all PROW overlapping the viewport. */
    suspend fun getProwInBounds(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        limit: Int = 1000
    ): String = withContext(Dispatchers.IO) {
        val db = database ?: return@withContext EMPTY_FEATURE_COLLECTION
        val json = StringBuilder(64 * 1024)
        json.append("{\"type\":\"FeatureCollection\",\"features\":[")
        var first = true
        val reader = WKBReader()

        db.rawQuery(
            """
            SELECT p.ref_name, p.route_type, p.wkb
            FROM prow_routes p
            JOIN (
                SELECT DISTINCT route_id FROM prow_grid
                WHERE gx BETWEEN ? AND ? AND gy BETWEEN ? AND ?
            ) g ON g.route_id = p.id
            WHERE p.max_lat >= ? AND p.min_lat <= ?
              AND p.max_lon >= ? AND p.min_lon <= ?
            LIMIT ?
            """.trimIndent(),
            boundsArgs(minLat, maxLat, minLon, maxLon, limit)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val blob = cursor.getBlob(2) ?: continue
                val geometry = try {
                    reader.read(blob)
                } catch (e: Exception) {
                    continue
                }
                if (!first) json.append(',')
                first = false
                json.append("{\"type\":\"Feature\",\"properties\":{\"ref_name\":\"")
                    .append(escapeJson(cursor.getString(0) ?: ""))
                    .append("\",\"route_type\":\"")
                    .append(escapeJson(cursor.getString(1) ?: ""))
                    .append("\"},\"geometry\":")
                appendLineGeometryJson(json, geometry)
                json.append('}')
            }
        }

        json.append("]}")
        json.toString()
    }

    /** GeoJSON for adopted (publicly maintained) roads overlapping the viewport. */
    suspend fun getAdoptedRoadsInBounds(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        limit: Int = 2500
    ): String = withContext(Dispatchers.IO) {
        val db = database ?: return@withContext EMPTY_FEATURE_COLLECTION
        val json = StringBuilder(64 * 1024)
        json.append("{\"type\":\"FeatureCollection\",\"features\":[")
        var first = true
        val reader = WKBReader()

        db.rawQuery(
            """
            SELECT a.name, a.ref, a.highway, a.match_source, a.wkb
            FROM adopted_roads a
            JOIN (
                SELECT DISTINCT road_id FROM adopted_roads_grid
                WHERE gx BETWEEN ? AND ? AND gy BETWEEN ? AND ?
            ) g ON g.road_id = a.id
            WHERE a.max_lat >= ? AND a.min_lat <= ?
              AND a.max_lon >= ? AND a.min_lon <= ?
            LIMIT ?
            """.trimIndent(),
            boundsArgs(minLat, maxLat, minLon, maxLon, limit)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val blob = cursor.getBlob(4) ?: continue
                val geometry = try {
                    reader.read(blob)
                } catch (e: Exception) {
                    continue
                }
                if (!first) json.append(',')
                first = false
                json.append("{\"type\":\"Feature\",\"properties\":{\"name\":\"")
                    .append(escapeJson(cursor.getString(0) ?: ""))
                    .append("\",\"ref\":\"")
                    .append(escapeJson(cursor.getString(1) ?: ""))
                    .append("\",\"highway\":\"")
                    .append(escapeJson(cursor.getString(2) ?: ""))
                    .append("\",\"match_source\":\"")
                    .append(escapeJson(cursor.getString(3) ?: ""))
                    .append("\"},\"geometry\":")
                appendLineGeometryJson(json, geometry)
                json.append('}')
            }
        }

        json.append("]}")
        json.toString()
    }

    /** GeoJSON polygons for public parks / open space overlapping the viewport. */
    suspend fun getPublicSpacesInBounds(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        limit: Int = 500
    ): String = withContext(Dispatchers.IO) {
        val db = database ?: return@withContext EMPTY_FEATURE_COLLECTION
        val json = StringBuilder(32 * 1024)
        json.append("{\"type\":\"FeatureCollection\",\"features\":[")
        var first = true
        val reader = WKBReader()

        db.rawQuery(
            """
            SELECT s.name, s.space_type, s.wkb
            FROM public_spaces s
            JOIN (
                SELECT DISTINCT space_id FROM public_spaces_grid
                WHERE gx BETWEEN ? AND ? AND gy BETWEEN ? AND ?
            ) g ON g.space_id = s.id
            WHERE s.max_lat >= ? AND s.min_lat <= ?
              AND s.max_lon >= ? AND s.min_lon <= ?
            LIMIT ?
            """.trimIndent(),
            boundsArgs(minLat, maxLat, minLon, maxLon, limit)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val blob = cursor.getBlob(2) ?: continue
                val geometry = try {
                    reader.read(blob)
                } catch (e: Exception) {
                    continue
                }
                if (!first) json.append(',')
                first = false
                json.append("{\"type\":\"Feature\",\"properties\":{\"name\":\"")
                    .append(escapeJson(cursor.getString(0) ?: ""))
                    .append("\",\"space_type\":\"")
                    .append(escapeJson(cursor.getString(1) ?: ""))
                    .append("\"},\"geometry\":")
                appendPolygonGeometryJson(json, geometry)
                json.append('}')
            }
        }

        json.append("]}")
        json.toString()
    }

    /** GeoJSON for all access-tagged OSM ways overlapping the viewport. */
    suspend fun getOsmAccessInBounds(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        limit: Int = 3000
    ): String = withContext(Dispatchers.IO) {
        val db = database ?: return@withContext EMPTY_FEATURE_COLLECTION
        val json = StringBuilder(64 * 1024)
        json.append("{\"type\":\"FeatureCollection\",\"features\":[")
        var first = true
        val reader = WKBReader()

        db.rawQuery(
            """
            SELECT o.category, o.access_tag, o.name, o.wkb
            FROM osm_ways o
            JOIN (
                SELECT DISTINCT way_id FROM osm_grid
                WHERE gx BETWEEN ? AND ? AND gy BETWEEN ? AND ?
            ) g ON g.way_id = o.id
            WHERE o.max_lat >= ? AND o.min_lat <= ?
              AND o.max_lon >= ? AND o.min_lon <= ?
            ORDER BY CASE o.category
                WHEN 'private_road' THEN 0
                WHEN 'restricted_road' THEN 1
                WHEN 'permissive_path' THEN 2
                ELSE 3
            END
            LIMIT ?
            """.trimIndent(),
            boundsArgs(minLat, maxLat, minLon, maxLon, limit)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val blob = cursor.getBlob(3) ?: continue
                val geometry = try {
                    reader.read(blob)
                } catch (e: Exception) {
                    continue
                }
                if (!first) json.append(',')
                first = false
                json.append("{\"type\":\"Feature\",\"properties\":{\"category\":\"")
                    .append(escapeJson(cursor.getString(0) ?: ""))
                    .append("\",\"access_tag\":\"")
                    .append(escapeJson(cursor.getString(1) ?: ""))
                    .append("\",\"name\":\"")
                    .append(escapeJson(cursor.getString(2) ?: ""))
                    .append("\"},\"geometry\":")
                appendLineGeometryJson(json, geometry)
                json.append('}')
            }
        }

        json.append("]}")
        json.toString()
    }

    /** GeoJSON for overhead power lines overlapping the viewport. */
    suspend fun getPowerLinesInBounds(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        limit: Int = 2000
    ): String = withContext(Dispatchers.IO) {
        val db = database ?: return@withContext EMPTY_FEATURE_COLLECTION
        val json = StringBuilder(32 * 1024)
        json.append("{\"type\":\"FeatureCollection\",\"features\":[")
        var first = true
        val reader = WKBReader()

        db.rawQuery(
            """
            SELECT l.power_type, l.voltage, l.wkb
            FROM power_lines l
            JOIN (
                SELECT DISTINCT line_id FROM power_lines_grid
                WHERE gx BETWEEN ? AND ? AND gy BETWEEN ? AND ?
            ) g ON g.line_id = l.id
            WHERE l.max_lat >= ? AND l.min_lat <= ?
              AND l.max_lon >= ? AND l.min_lon <= ?
            LIMIT ?
            """.trimIndent(),
            boundsArgs(minLat, maxLat, minLon, maxLon, limit)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val blob = cursor.getBlob(2) ?: continue
                val geometry = try {
                    reader.read(blob)
                } catch (e: Exception) {
                    continue
                }
                if (!first) json.append(',')
                first = false
                json.append("{\"type\":\"Feature\",\"properties\":{\"power_type\":\"")
                    .append(escapeJson(cursor.getString(0) ?: "line"))
                    .append("\",\"voltage\":\"")
                    .append(escapeJson(cursor.getString(1) ?: ""))
                    .append("\"},\"geometry\":")
                appendLineGeometryJson(json, geometry)
                json.append('}')
            }
        }

        json.append("]}")
        json.toString()
    }

    /** GeoJSON for pylons, poles and masts overlapping the viewport. */
    suspend fun getPowerNodesInBounds(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        limit: Int = 4000
    ): String = withContext(Dispatchers.IO) {
        val db = database ?: return@withContext EMPTY_FEATURE_COLLECTION
        val json = StringBuilder(32 * 1024)
        json.append("{\"type\":\"FeatureCollection\",\"features\":[")
        var first = true

        db.rawQuery(
            """
            SELECT n.node_type, n.height, n.lon, n.lat
            FROM power_nodes n
            JOIN (
                SELECT DISTINCT node_id FROM power_nodes_grid
                WHERE gx BETWEEN ? AND ? AND gy BETWEEN ? AND ?
            ) g ON g.node_id = n.id
            WHERE n.lat BETWEEN ? AND ? AND n.lon BETWEEN ? AND ?
            LIMIT ?
            """.trimIndent(),
            arrayOf(
                floor(minLon / GRID_CELL).toInt().toString(),
                floor(maxLon / GRID_CELL).toInt().toString(),
                floor(minLat / GRID_CELL).toInt().toString(),
                floor(maxLat / GRID_CELL).toInt().toString(),
                minLat.toString(), maxLat.toString(),
                minLon.toString(), maxLon.toString(),
                limit.toString()
            )
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val lon = cursor.getDouble(2)
                val lat = cursor.getDouble(3)
                if (!first) json.append(',')
                first = false
                json.append("{\"type\":\"Feature\",\"properties\":{\"node_type\":\"")
                    .append(escapeJson(cursor.getString(0) ?: ""))
                    .append("\",\"height\":\"")
                    .append(escapeJson(cursor.getString(1) ?: ""))
                    .append("\"},\"geometry\":{\"type\":\"Point\",\"coordinates\":[")
                    .append(lon).append(',').append(lat).append("]}}")
            }
        }

        json.append("]}")
        json.toString()
    }

    companion object {
        private const val ASSET_NAME = "access_layers.db"
        private const val DB_NAME = "access_layers.db"

        /** Bump whenever access_layers.db changes so phones re-copy the asset. */
        private const val ASSET_VERSION = 4
        private const val META_PREFS = "access_layers_meta"
        private const val KEY_ASSET_VERSION = "access_layers_asset_version"

        private const val GRID_CELL = 0.005
        private const val METRES_PER_DEGREE_LAT = 111_320.0
        private const val PROW_RADIUS_METRES = 25.0
        private const val OSM_RADIUS_METRES = 20.0
        private const val PUBLIC_FOOTWAY_RADIUS_METRES = 15.0
        private const val ADOPTED_ROAD_RADIUS_METRES = 18.0

        private const val CATEGORY_PUBLIC_FOOTWAY = "public_footway"

        const val EMPTY_FEATURE_COLLECTION = "{\"type\":\"FeatureCollection\",\"features\":[]}"

        private val GEOMETRY_FACTORY = GeometryFactory()

        private fun boundsArgs(
            minLat: Double,
            maxLat: Double,
            minLon: Double,
            maxLon: Double,
            limit: Int
        ): Array<String> = arrayOf(
            floor(minLon / GRID_CELL).toInt().toString(),
            floor(maxLon / GRID_CELL).toInt().toString(),
            floor(minLat / GRID_CELL).toInt().toString(),
            floor(maxLat / GRID_CELL).toInt().toString(),
            minLat.toString(), maxLat.toString(),
            minLon.toString(), maxLon.toString(),
            limit.toString()
        )

        /** Metric distance from a point to a line geometry. */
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
            value.replace("\\", "\\\\").replace("\"", "\\\"")
    }
}

// ---------------------------------------------------------------------------
// Line GeoJSON serialisation
// ---------------------------------------------------------------------------
private fun appendLineGeometryJson(json: StringBuilder, geometry: Geometry) {
    when (geometry) {
        is LineString -> {
            json.append("{\"type\":\"LineString\",\"coordinates\":")
            appendLineJson(json, geometry)
            json.append('}')
        }
        is MultiLineString -> {
            json.append("{\"type\":\"MultiLineString\",\"coordinates\":[")
            for (i in 0 until geometry.numGeometries) {
                if (i > 0) json.append(',')
                appendLineJson(json, geometry.getGeometryN(i) as LineString)
            }
            json.append("]}")
        }
        else -> json.append("null")
    }
}

private fun appendLineJson(json: StringBuilder, line: LineString) {
    json.append('[')
    for (i in 0 until line.numPoints) {
        if (i > 0) json.append(',')
        val coordinate = line.getCoordinateN(i)
        json.append('[').append(coordinate.x).append(',').append(coordinate.y).append(']')
    }
    json.append(']')
}

private fun appendPolygonGeometryJson(json: StringBuilder, geometry: Geometry) {
    when (geometry) {
        is Polygon -> {
            json.append("{\"type\":\"Polygon\",\"coordinates\":[")
            appendRingJson(json, geometry.exteriorRing)
            for (i in 0 until geometry.numInteriorRing) {
                json.append(',')
                appendRingJson(json, geometry.getInteriorRingN(i))
            }
            json.append("]}")
        }
        is MultiPolygon -> {
            json.append("{\"type\":\"MultiPolygon\",\"coordinates\":[")
            for (i in 0 until geometry.numGeometries) {
                if (i > 0) json.append(',')
                val polygon = geometry.getGeometryN(i) as Polygon
                json.append('[')
                appendRingJson(json, polygon.exteriorRing)
                for (j in 0 until polygon.numInteriorRing) {
                    json.append(',')
                    appendRingJson(json, polygon.getInteriorRingN(j))
                }
                json.append(']')
            }
            json.append("]}")
        }
        else -> json.append("null")
    }
}

private fun appendRingJson(json: StringBuilder, ring: LinearRing) {
    json.append('[')
    for (i in 0 until ring.numPoints) {
        if (i > 0) json.append(',')
        val coordinate = ring.getCoordinateN(i)
        json.append('[').append(coordinate.x).append(',').append(coordinate.y).append(']')
    }
    json.append(']')
}
