package com.example.boundarychecker

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.OpenableColumns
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
 * Result of a point-in-polygon check against the HM Land Registry INSPIRE
 * parcels stored in one or more council packs.
 *
 * [distanceToEdgeMetres] is the distance to the nearest parcel boundary
 * (inside or outside); [inspireId] and [matchedGeometryWkb] are only set when
 * the point actually falls inside a registered parcel.
 */
data class BoundaryResult(
    val isInside: Boolean,
    val inspireId: String?,
    val distanceToEdgeMetres: Double,
    val matchedGeometryWkb: ByteArray?
)

/** A council INSPIRE pack: the bundled asset or a user-imported .db file. */
data class CouncilPack(
    val id: String,
    val name: String,
    val sizeBytes: Long,
    val isBundled: Boolean,
    val enabled: Boolean
)

/** Outcome of importing a .db pack through the Storage Access Framework. */
data class PackImportResult(
    val success: Boolean,
    val message: String
)

/**
 * Read-only repository over INSPIRE council packs.
 *
 * The default pack ships as an asset and is copied once into the app's
 * databases directory. Additional packs live in
 * getExternalFilesDir("council_packs") and can be enabled/disabled in
 * SharedPreferences. Every query merges the enabled packs.
 *
 * Lookups use a portable 0.002 degree grid table instead of SQLite R-Tree,
 * because Android's bundled SQLite often omits the R-Tree module.
 */
class InspireRepository {

    private class OpenPack(val pack: CouncilPack, val db: SQLiteDatabase)

    @Volatile
    private var bundledDatabase: SQLiteDatabase? = null

    private var openPacks: List<OpenPack> = emptyList()
    private var bundledEnabled = true

    private val lock = Any()

    val isReady: Boolean
        get() = bundledDatabase != null || openPacks.isNotEmpty()

    /**
     * Copies the bundled asset if missing or changed, opens it, then opens the
     * enabled external council packs. Returns false when nothing could be read.
     */
    suspend fun prepare(context: Context): Boolean = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (bundledDatabase != null) return@withContext true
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

                bundledDatabase = SQLiteDatabase.openDatabase(
                    target.path,
                    null,
                    SQLiteDatabase.OPEN_READONLY
                )
            } catch (e: Exception) {
                e.printStackTrace()
                bundledDatabase = null
            }

            bundledEnabled = isPackEnabled(context, BUNDLED_ID)
            openExternalPacksLocked(context)
            bundledDatabase != null || openPacks.isNotEmpty()
        }
    }

    // ------------------------------------------------------------------
    // Pack management
    // ------------------------------------------------------------------
    suspend fun listPacks(context: Context): List<CouncilPack> = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val packs = mutableListOf<CouncilPack>()
            val bundledFile = context.getDatabasePath(DB_NAME)
            val bundledName = bundledDatabase?.let { packName(it, BUNDLED_FALLBACK_NAME) }
                ?: BUNDLED_FALLBACK_NAME
            packs += CouncilPack(
                id = BUNDLED_ID,
                name = bundledName,
                sizeBytes = bundledFile.length(),
                isBundled = true,
                enabled = bundledEnabled
            )

            listPackFiles(context).forEach { file ->
                val enabled = isPackEnabled(context, file.name)
                val name = openPacks.firstOrNull { it.pack.id == file.name }?.pack?.name
                    ?: readPackName(file)
                packs += CouncilPack(
                    id = file.name,
                    name = name,
                    sizeBytes = file.length(),
                    isBundled = false,
                    enabled = enabled
                )
            }
            packs
        }
    }

    suspend fun setPackEnabled(context: Context, id: String, enabled: Boolean) =
        withContext(Dispatchers.IO) {
            packPrefs(context).edit().putBoolean(enabledKey(id), enabled).apply()
            synchronized(lock) {
                bundledEnabled = isPackEnabled(context, BUNDLED_ID)
                openExternalPacksLocked(context)
            }
        }

    suspend fun deletePack(context: Context, id: String): Boolean = withContext(Dispatchers.IO) {
        if (id == BUNDLED_ID) return@withContext false
        synchronized(lock) {
            openPacks.firstOrNull { it.pack.id == id }?.db?.let { db ->
                runCatching { db.close() }
            }
            openPacks = openPacks.filterNot { it.pack.id == id }
        }
        val dir = packsDir(context) ?: return@withContext false
        val file = File(dir, id)
        val deleted = file.exists() && file.delete()
        packPrefs(context).edit().remove(enabledKey(id)).apply()
        synchronized(lock) { openExternalPacksLocked(context) }
        deleted
    }

    /**
     * Validates a selected .db file (must contain plots + plot_grid), copies it
     * into council_packs/ and enables it.
     */
    suspend fun importPack(context: Context, uri: Uri): PackImportResult =
        withContext(Dispatchers.IO) {
            val dir = packsDir(context)
                ?: return@withContext PackImportResult(false, "External storage unavailable")
            dir.mkdirs()
            val temp = File(context.cacheDir, "council_import_${System.currentTimeMillis()}.db")
            try {
                val input = context.contentResolver.openInputStream(uri)
                    ?: return@withContext PackImportResult(false, "Could not read the selected file")
                input.use { source -> temp.outputStream().use { source.copyTo(it) } }

                validatePack(temp)?.let { problem ->
                    return@withContext PackImportResult(false, problem)
                }

                var base = sanitizeFileName(
                    displayNameFromUri(context, uri) ?: "council_pack.db"
                )
                if (!base.endsWith(".db", ignoreCase = true)) base += ".db"
                var target = File(dir, base)
                var index = 1
                while (target.exists()) {
                    target = File(dir, "${base.removeSuffix(".db")}-$index.db")
                    index++
                }
                temp.copyTo(target, overwrite = false)
                packPrefs(context).edit()
                    .putBoolean(enabledKey(target.name), true)
                    .apply()
                synchronized(lock) { openExternalPacksLocked(context) }
                PackImportResult(
                    true,
                    "Imported ${formatSize(target.length())} pack: ${target.name}"
                )
            } catch (e: Exception) {
                PackImportResult(false, "Import failed: ${e.message ?: "unknown error"}")
            } finally {
                temp.delete()
            }
        }

    // ------------------------------------------------------------------
    // Spatial queries
    // ------------------------------------------------------------------
    /**
     * Checks a WGS84 point against every enabled pack, returning the containing
     * parcel closest to the point, or the distance to the nearest boundary.
     */
    suspend fun checkPoint(lat: Double, lon: Double): BoundaryResult? =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                val databases = activeDatabasesLocked()
                if (databases.isEmpty()) return@withContext null

                val gx = floor(lon / GRID_CELL).toInt()
                val gy = floor(lat / GRID_CELL).toInt()

                // ~30 m buffer so a point just outside a plot still finds it
                val bufferLat = BBOX_BUFFER_METRES / METRES_PER_DEGREE_LAT
                val bufferLon = BBOX_BUFFER_METRES /
                    (METRES_PER_DEGREE_LAT * cos(Math.toRadians(lat)).coerceAtLeast(0.1))

                val point = GEOMETRY_FACTORY.createPoint(Coordinate(lon, lat))
                val reader = WKBReader()

                var bestInside: BoundaryResult? = null
                var nearestDistance = Double.MAX_VALUE

                for (db in databases) {
                    db.rawQuery(
                        """
                        SELECT DISTINCT p.inspire_id, p.wkb
                        FROM plots p
                        JOIN plot_grid g ON g.plot_id = p.id
                        WHERE g.gx BETWEEN ? AND ? AND g.gy BETWEEN ? AND ?
                          AND p.max_lat >= ? AND p.min_lat <= ?
                          AND p.max_lon >= ? AND p.min_lon <= ?
                        """.trimIndent(),
                        arrayOf(
                            (gx - 1).toString(), (gx + 1).toString(),
                            (gy - 1).toString(), (gy + 1).toString(),
                            (lat - bufferLat).toString(), (lat + bufferLat).toString(),
                            (lon - bufferLon).toString(), (lon + bufferLon).toString()
                        )
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            val inspireId = cursor.getString(0)
                            val wkb = cursor.getBlob(1) ?: continue
                            val geometry = try {
                                reader.read(wkb)
                            } catch (e: Exception) {
                                continue
                            }
                            val distance = distanceToBoundaryMetres(geometry, point, lat)
                            val inside = try {
                                geometry.contains(point)
                            } catch (e: Exception) {
                                false
                            }

                            if (inside && (bestInside == null ||
                                    distance < bestInside!!.distanceToEdgeMetres)
                            ) {
                                bestInside = BoundaryResult(
                                    isInside = true,
                                    inspireId = inspireId,
                                    distanceToEdgeMetres = distance,
                                    matchedGeometryWkb = wkb
                                )
                            }
                            if (distance < nearestDistance) {
                                nearestDistance = distance
                            }
                        }
                    }
                }

                bestInside ?: BoundaryResult(
                    isInside = false,
                    inspireId = null,
                    distanceToEdgeMetres = nearestDistance,
                    matchedGeometryWkb = null
                )
            }
        }

    /**
     * Builds a GeoJSON FeatureCollection of registered parcels overlapping the
     * given WGS84 bounds, merged across enabled packs and limited to [limit].
     */
    suspend fun getPlotsInBounds(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        limit: Int = 1500
    ): String = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val databases = activeDatabasesLocked()
            if (databases.isEmpty()) return@withContext EMPTY_FEATURE_COLLECTION

            val gxMin = floor(minLon / GRID_CELL).toInt()
            val gxMax = floor(maxLon / GRID_CELL).toInt()
            val gyMin = floor(minLat / GRID_CELL).toInt()
            val gyMax = floor(maxLat / GRID_CELL).toInt()

            val reader = WKBReader()
            val json = StringBuilder(64 * 1024)
            json.append("{\"type\":\"FeatureCollection\",\"features\":[")
            var first = true
            var remaining = limit
            val seen = HashSet<String>()

            for (db in databases) {
                if (remaining <= 0) break
                db.rawQuery(
                    """
                    SELECT p.inspire_id, p.wkb
                    FROM plots p
                    JOIN (
                        SELECT DISTINCT plot_id
                        FROM plot_grid
                        WHERE gx BETWEEN ? AND ? AND gy BETWEEN ? AND ?
                    ) g ON g.plot_id = p.id
                    WHERE p.max_lat >= ? AND p.min_lat <= ?
                      AND p.max_lon >= ? AND p.min_lon <= ?
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(
                        gxMin.toString(), gxMax.toString(),
                        gyMin.toString(), gyMax.toString(),
                        minLat.toString(), maxLat.toString(),
                        minLon.toString(), maxLon.toString(),
                        remaining.toString()
                    )
                ).use { cursor ->
                    while (cursor.moveToNext() && remaining > 0) {
                        val inspireId = cursor.getString(0)
                        val wkb = cursor.getBlob(1) ?: continue
                        if (inspireId != null && !seen.add(inspireId)) continue
                        val geometry = try {
                            reader.read(wkb)
                        } catch (e: Exception) {
                            continue
                        }
                        if (!first) json.append(',')
                        first = false
                        json.append("{\"type\":\"Feature\",\"properties\":{\"inspire_id\":\"")
                            .append(escapeJson(inspireId ?: ""))
                            .append("\"},\"geometry\":")
                        appendGeometryJson(json, geometry)
                        json.append('}')
                        remaining--
                    }
                }
            }

            json.append("]}")
            json.toString()
        }
    }

    // ------------------------------------------------------------------
    // Pack internals
    // ------------------------------------------------------------------
    private fun activeDatabasesLocked(): List<SQLiteDatabase> {
        val databases = mutableListOf<SQLiteDatabase>()
        if (bundledEnabled) bundledDatabase?.let { databases.add(it) }
        databases.addAll(openPacks.map { it.db })
        return databases
    }

    private fun openExternalPacksLocked(context: Context) {
        openPacks.forEach { runCatching { it.db.close() } }
        openPacks = emptyList()

        val files = listPackFiles(context)
        openPacks = files.filter { isPackEnabled(context, it.name) }.mapNotNull { file ->
            try {
                val db = SQLiteDatabase.openDatabase(
                    file.path, null, SQLiteDatabase.OPEN_READONLY
                )
                OpenPack(
                    pack = CouncilPack(
                        id = file.name,
                        name = packName(db, prettyName(file)),
                        sizeBytes = file.length(),
                        isBundled = false,
                        enabled = true
                    ),
                    db = db
                )
            } catch (e: Exception) {
                null
            }
        }
    }

    private fun listPackFiles(context: Context): List<File> {
        val dir = packsDir(context) ?: return emptyList()
        if (!dir.exists() && !dir.mkdirs()) return emptyList()
        return dir.listFiles { file ->
            file.isFile && file.extension.equals("db", ignoreCase = true)
        }?.sortedBy { it.name } ?: emptyList()
    }

    private fun packsDir(context: Context): File? =
        context.getExternalFilesDir(PACK_DIR_NAME)

    private fun readPackName(file: File): String {
        var db: SQLiteDatabase? = null
        return try {
            db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
            packName(db, prettyName(file))
        } catch (e: Exception) {
            prettyName(file)
        } finally {
            runCatching { db?.close() }
        }
    }

    private fun packName(db: SQLiteDatabase, fallback: String): String = try {
        db.rawQuery(
            "SELECT value FROM metadata WHERE key = 'council_name'", null
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } ?: fallback
            else fallback
        }
    } catch (e: Exception) {
        fallback
    }

    private fun prettyName(file: File): String =
        file.name.removeSuffix(".db").replace('_', ' ').ifBlank { file.name }

    private fun validatePack(file: File): String? {
        if (!file.exists() || file.length() == 0L) return "The selected file is empty"
        var db: SQLiteDatabase? = null
        return try {
            db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
            val tables = mutableSetOf<String>()
            db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { cursor ->
                while (cursor.moveToNext()) tables.add(cursor.getString(0).lowercase())
            }
            if (!tables.contains("plots") || !tables.contains("plot_grid")) {
                return "Not an INSPIRE pack: plots / plot_grid tables missing"
            }
            val columns = mutableSetOf<String>()
            db.rawQuery("PRAGMA table_info(plots)", null).use { cursor ->
                while (cursor.moveToNext()) columns.add(cursor.getString(1).lowercase())
            }
            val required = listOf("inspire_id", "min_lon", "max_lon", "min_lat", "max_lat", "wkb")
            if (!columns.containsAll(required)) return "Pack schema is incompatible"
            null
        } catch (e: Exception) {
            "Not a readable SQLite database"
        } finally {
            runCatching { db?.close() }
        }
    }

    private fun displayNameFromUri(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (e: Exception) {
        null
    }

    private fun sanitizeFileName(name: String): String {
        val cleaned = name.substringAfterLast('/').substringAfterLast('\\')
            .map { if (it.isLetterOrDigit() || it == '.' || it == '_' || it == '-') it else '_' }
            .joinToString("")
        return cleaned.ifBlank { "council_pack.db" }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format("%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun packPrefs(context: Context) =
        context.getSharedPreferences(PACK_PREFS, Context.MODE_PRIVATE)

    private fun isPackEnabled(context: Context, id: String): Boolean =
        packPrefs(context).getBoolean(enabledKey(id), true)

    private fun enabledKey(id: String): String = "pack_enabled_$id"

    companion object {
        private const val ASSET_NAME = "inspire_plots.db"
        private const val DB_NAME = "inspire_plots.db"
        private const val GRID_CELL = 0.002
        private const val METRES_PER_DEGREE_LAT = 111_320.0
        private const val BBOX_BUFFER_METRES = 30.0

        private const val BUNDLED_ID = "bundled"
        private const val BUNDLED_FALLBACK_NAME = "North Lincolnshire Council (bundled)"
        private const val PACK_DIR_NAME = "council_packs"
        private const val PACK_PREFS = "council_packs"

        const val EMPTY_FEATURE_COLLECTION = "{\"type\":\"FeatureCollection\",\"features\":[]}"

        private val GEOMETRY_FACTORY = GeometryFactory()

        /** Converts a WKB blob into a GeoJSON Feature string. */
        fun wkbToGeoJson(wkb: ByteArray): String? = try {
            val geometry = WKBReader().read(wkb)
            val json = StringBuilder(4096)
            json.append("{\"type\":\"Feature\",\"properties\":{},\"geometry\":")
            appendGeometryJson(json, geometry)
            json.append('}')
            json.toString()
        } catch (e: Exception) {
            null
        }

        /**
         * Distance in metres between a geometry's boundary (the rings) and a
         * point. Measuring against the polygon itself would return 0 for any
         * point inside it, because the point is part of the closed area.
         */
        private fun distanceToBoundaryMetres(
            geometry: Geometry,
            point: Point,
            lat: Double
        ): Double {
            val boundary = try {
                geometry.boundary
            } catch (e: Exception) {
                null
            }
            if (boundary == null || boundary.isEmpty) return Double.MAX_VALUE

            val nearest = try {
                DistanceOp.nearestPoints(boundary, point)
            } catch (e: Exception) {
                null
            } ?: return Double.MAX_VALUE
            if (nearest.size < 2) return Double.MAX_VALUE
            val boundaryPoint = nearest[0]
            val dx = (boundaryPoint.x - point.x) * METRES_PER_DEGREE_LAT *
                cos(Math.toRadians(lat))
            val dy = (boundaryPoint.y - point.y) * METRES_PER_DEGREE_LAT
            return sqrt(dx * dx + dy * dy)
        }

        private fun escapeJson(value: String): String =
            value.replace("\\", "\\\\").replace("\"", "\\\"")
    }
}

// ---------------------------------------------------------------------------
// GeoJSON serialisation helpers (shared with InspireRepository.wkbToGeoJson)
// ---------------------------------------------------------------------------
private fun appendGeometryJson(json: StringBuilder, geometry: Geometry) {
    when (geometry) {
        is Polygon -> {
            json.append("{\"type\":\"Polygon\",\"coordinates\":")
            appendPolygonJson(json, geometry)
            json.append('}')
        }
        is MultiPolygon -> {
            json.append("{\"type\":\"MultiPolygon\",\"coordinates\":[")
            for (i in 0 until geometry.numGeometries) {
                if (i > 0) json.append(',')
                appendPolygonJson(json, geometry.getGeometryN(i) as Polygon)
            }
            json.append("]}")
        }
        else -> json.append("null")
    }
}

private fun appendPolygonJson(json: StringBuilder, polygon: Polygon) {
    json.append('[')
    appendRingJson(json, polygon.exteriorRing)
    for (i in 0 until polygon.numInteriorRing) {
        json.append(',')
        appendRingJson(json, polygon.getInteriorRingN(i))
    }
    json.append(']')
}

private fun appendRingJson(json: StringBuilder, ring: LineString?) {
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
