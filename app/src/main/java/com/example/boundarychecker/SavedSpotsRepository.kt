package com.example.boundarychecker

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class SavedSpot(
    val id: Long = 0L,
    val name: String,
    val lat: Double,
    val lon: Double,
    val status: String,
    val notes: String?,
    val inspireId: String?,
    val createdUtc: String
) {
    val isVerifiedPublic: Boolean get() = status == SavedSpotsRepository.STATUS_VERIFIED
    val isAvoid: Boolean get() = status == SavedSpotsRepository.STATUS_AVOID
}

/** Local store for inspected TOAL spots, kept separate from the read-only assets. */
class SavedSpotsRepository(context: Context) : SQLiteOpenHelper(
    context.applicationContext, DB_NAME, null, DB_VERSION
) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE spots (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                lat REAL NOT NULL,
                lon REAL NOT NULL,
                status TEXT NOT NULL,
                notes TEXT,
                inspire_id TEXT,
                created_utc TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Version 1 is the first schema.
    }

    fun getAll(): List<SavedSpot> {
        val spots = ArrayList<SavedSpot>()
        readableDatabase.query(
            "spots", null, null, null, null, null, "created_utc DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                spots.add(
                    SavedSpot(
                        id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
                        name = cursor.getString(cursor.getColumnIndexOrThrow("name")),
                        lat = cursor.getDouble(cursor.getColumnIndexOrThrow("lat")),
                        lon = cursor.getDouble(cursor.getColumnIndexOrThrow("lon")),
                        status = cursor.getString(cursor.getColumnIndexOrThrow("status")),
                        notes = cursor.getString(cursor.getColumnIndexOrThrow("notes")),
                        inspireId = cursor.getString(
                            cursor.getColumnIndexOrThrow("inspire_id")
                        ),
                        createdUtc = cursor.getString(
                            cursor.getColumnIndexOrThrow("created_utc")
                        )
                    )
                )
            }
        }
        return spots
    }

    fun getById(id: Long): SavedSpot? = getAll().firstOrNull { it.id == id }

    fun insert(spot: SavedSpot): Long {
        val values = ContentValues().apply {
            put("name", spot.name)
            put("lat", spot.lat)
            put("lon", spot.lon)
            put("status", spot.status)
            put("notes", spot.notes)
            put("inspire_id", spot.inspireId)
            put("created_utc", spot.createdUtc)
        }
        return writableDatabase.insert("spots", null, values)
    }

    fun update(spot: SavedSpot): Int {
        val values = ContentValues().apply {
            put("name", spot.name)
            put("lat", spot.lat)
            put("lon", spot.lon)
            put("status", spot.status)
            put("notes", spot.notes)
            put("inspire_id", spot.inspireId)
        }
        return writableDatabase.update(
            "spots", values, "id = ?", arrayOf(spot.id.toString())
        )
    }

    fun delete(id: Long): Int =
        writableDatabase.delete("spots", "id = ?", arrayOf(id.toString()))

    companion object {
        private const val DB_NAME = "saved_spots.db"
        private const val DB_VERSION = 1

        const val STATUS_VERIFIED = "verified_public"
        const val STATUS_AVOID = "avoid_private"
        const val STATUS_RECON = "needs_recon"

        fun statusLabel(status: String): String = when (status) {
            STATUS_VERIFIED -> "Verified public"
            STATUS_AVOID -> "Avoid / private"
            STATUS_RECON -> "Needs recon"
            else -> status
        }

        fun statusColor(status: String): Int = when (status) {
            STATUS_VERIFIED -> 0xFF2E7D32.toInt()
            STATUS_AVOID -> 0xFFD32F2F.toInt()
            STATUS_RECON -> 0xFFF9A825.toInt()
            else -> 0xFFF9A825.toInt()
        }
    }
}
