package com.example.boundarychecker

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max

/**
 * Composites the rendered map with a timestamped evidence footer and writes
 * the PNG into the public gallery (Pictures/BoundaryChecker).
 */
object SnapshotHelper {

    data class ProofInfo(
        val mode: String,
        val latitude: Double,
        val longitude: Double,
        val groundVerdict: String,
        val groundDetails: String?,
        val airspaceStatus: String
    )

    suspend fun saveToGallery(
        context: Context,
        mapBitmap: Bitmap,
        info: ProofInfo,
        drawReticle: Boolean
    ): Uri? {
        val now = Date()
        val localStamp = SimpleDateFormat(
            "yyyy-MM-dd HH:mm:ss z", Locale.UK
        ).format(now)
        val utcStamp = SimpleDateFormat(
            "yyyy-MM-dd HH:mm:ss 'UTC'", Locale.UK
        ).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(now)
        val fileName = "boundary_" + SimpleDateFormat(
            "yyyyMMdd_HHmmss", Locale.UK
        ).format(now) + ".png"

        val composite = withContext(Dispatchers.Default) {
            compose(mapBitmap, info, localStamp, utcStamp, drawReticle)
        }
        return withContext(Dispatchers.IO) {
            writeToGallery(context, composite, fileName)
        }
    }

    private fun compose(
        mapBitmap: Bitmap,
        info: ProofInfo,
        localStamp: String,
        utcStamp: String,
        drawReticle: Boolean
    ): Bitmap {
        val width = mapBitmap.width
        val height = mapBitmap.height
        val scale = width / 1200f
        val textSize = max(22f, 27f * scale)
        val lineHeight = (textSize * 1.38f).toInt()
        val padding = max(20, (textSize * 0.9f).toInt())

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            this.textSize = textSize
            typeface = Typeface.MONOSPACE
        }

        val maxTextWidth = width - padding * 2
        val lines = ArrayList<String>()
        fun addWrapped(text: String) {
            lines.addAll(wrapText(text, paint, maxTextWidth.toFloat()))
        }

        addWrapped("$localStamp / $utcStamp")
        addWrapped(
            String.format(
                Locale.UK, "%.6f, %.6f · %s", info.latitude, info.longitude, info.mode
            )
        )
        addWrapped("GROUND: ${info.groundVerdict}")
        info.groundDetails?.takeIf { it.isNotBlank() }?.let {
            addWrapped("DETAIL: $it")
        }
        addWrapped("AIRSPACE: ${info.airspaceStatus}")

        val footerHeight = padding * 2 + lines.size * lineHeight
        val composite = Bitmap.createBitmap(
            width, height + footerHeight, Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(composite)
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(mapBitmap, 0f, 0f, null)

        if (drawReticle) {
            drawCentreReticle(canvas, width / 2f, height / 2f, scale)
        }

        val footerTop = height.toFloat()
        val footerPaint = Paint().apply { color = 0xF21A1A1A.toInt() }
        canvas.drawRect(
            0f, footerTop, width.toFloat(), composite.height.toFloat(), footerPaint
        )
        val accentPaint = Paint().apply {
            color = Color.parseColor("#FFD600")
            strokeWidth = max(2f, 3f * scale)
        }
        canvas.drawLine(
            0f, footerTop, width.toFloat(), footerTop, accentPaint
        )

        var baseline = footerTop + padding + textSize
        for (line in lines) {
            canvas.drawText(line, padding.toFloat(), baseline, paint)
            baseline += lineHeight
        }
        return composite
    }

    private fun wrapText(text: String, paint: Paint, maxWidth: Float): List<String> {
        if (paint.measureText(text) <= maxWidth) return listOf(text)
        val result = ArrayList<String>()
        val current = StringBuilder()
        for (word in text.split(" ")) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (paint.measureText(candidate) <= maxWidth) {
                current.setLength(0)
                current.append(candidate)
            } else {
                if (current.isNotEmpty()) result.add(current.toString())
                current.setLength(0)
                current.append(word)
            }
        }
        if (current.isNotEmpty()) result.add(current.toString())
        return result
    }

    private fun drawCentreReticle(canvas: Canvas, cx: Float, cy: Float, scale: Float) {
        val arm = 30f * scale
        val gap = 10f * scale
        val radius = 12f * scale
        val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCC000000.toInt()
            style = Paint.Style.STROKE
            strokeWidth = max(5f, 6f * scale)
            strokeCap = Paint.Cap.ROUND
        }
        val white = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = max(2f, 2.4f * scale)
            strokeCap = Paint.Cap.ROUND
        }
        fun draw(paint: Paint) {
            canvas.drawLine(cx - arm, cy, cx - gap, cy, paint)
            canvas.drawLine(cx + gap, cy, cx + arm, cy, paint)
            canvas.drawLine(cx, cy - arm, cx, cy - gap, paint)
            canvas.drawLine(cx, cy + gap, cx, cy + arm, paint)
            canvas.drawCircle(cx, cy, radius, paint)
        }
        draw(halo)
        draw(white)
    }

    private fun writeToGallery(
        context: Context,
        bitmap: Bitmap,
        fileName: String
    ): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(
                MediaStore.Images.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_PICTURES}/BoundaryChecker"
            )
            values.put(MediaStore.Images.Media.IS_PENDING, 1)
            val uri = resolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            ) ?: return null
            return try {
                resolver.openOutputStream(uri)?.use { output ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                        throw IOException("PNG encode failed")
                    }
                } ?: throw IOException("Could not open gallery stream")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                uri
            } catch (e: Exception) {
                e.printStackTrace()
                resolver.delete(uri, null, null)
                null
            }
        }

        @Suppress("DEPRECATION")
        val pictures = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_PICTURES
        )
        val directory = File(pictures, "BoundaryChecker")
        if (!directory.exists() && !directory.mkdirs()) return null
        val file = File(directory, fileName)
        try {
            FileOutputStream(file).use { output ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    throw IOException("PNG encode failed")
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        }

        @Suppress("DEPRECATION")
        values.put(MediaStore.Images.Media.DATA, file.absolutePath)
        val uri = resolver.insert(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
        )
        if (uri == null) {
            android.media.MediaScannerConnection.scanFile(
                context, arrayOf(file.absolutePath), arrayOf("image/png"), null
            )
        }
        return uri
    }
}
