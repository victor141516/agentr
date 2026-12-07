package com.agentr.device.screen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import com.agentr.tools.ToolImages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Downscales screenshots for the model, optionally drawing numbered element boxes (set-of-marks). */
object ScreenImages {
    private const val MAX_EDGE = 1600
    private const val JPEG_QUALITY = 80

    private val palette = intArrayOf(
        0xFFE53935.toInt(), 0xFF1E88E5.toInt(), 0xFF43A047.toInt(), 0xFF8E24AA.toInt(),
        0xFFF4511E.toInt(), 0xFF00897B.toInt(), 0xFF3949AB.toInt(), 0xFFD81B60.toInt(),
        0xFF6D4C41.toInt(), 0xFF00ACC1.toInt(), 0xFF7CB342.toInt(), 0xFFFFB300.toInt(),
    )

    class Saved(val file: File, val info: ScreenshotInfo)

    /** Writes [screen] (screen-sized, not recycled here) as a JPEG under filesDir/media, boxing [marks]. */
    suspend fun save(context: Context, screen: Bitmap, marks: List<ScreenElement>): Saved = withContext(Dispatchers.Default) {
        val scale = min(1.0, MAX_EDGE.toDouble() / max(screen.width, screen.height))
        val width = (screen.width * scale).roundToInt().coerceAtLeast(1)
        val height = (screen.height * scale).roundToInt().coerceAtLeast(1)
        val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawBitmap(screen, null, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
        if (marks.isNotEmpty()) drawMarks(canvas, marks, width.toFloat() / screen.width, height.toFloat() / screen.height)
        val file = File(ToolImages.mediaDir(context), "screen_${System.currentTimeMillis()}.jpg")
        try {
            withContext(Dispatchers.IO) { file.outputStream().use { image.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) } }
        } finally {
            image.recycle()
        }
        Saved(file, ScreenshotInfo(width, height, screen.width, screen.height))
    }

    private fun drawMarks(canvas: Canvas, marks: List<ScreenElement>, sx: Float, sy: Float) {
        val longEdge = max(canvas.width, canvas.height)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(2f, longEdge * 0.0022f)
        }
        val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (longEdge * 0.014f).coerceIn(13f, 24f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val padding = label.textSize * 0.25f
        val badgeHeight = label.textSize + padding * 2
        // Large containers first so the labels of small elements stay on top.
        for (element in marks.sortedByDescending { it.bounds.width().toLong() * it.bounds.height() }) {
            val color = palette[element.id % palette.size]
            val box = RectF(element.bounds.left * sx, element.bounds.top * sy, element.bounds.right * sx, element.bounds.bottom * sy)
            stroke.color = color
            canvas.drawRect(box, stroke)
            val text = element.id.toString()
            val badgeWidth = label.measureText(text) + padding * 2
            val left = box.left.coerceIn(0f, canvas.width - badgeWidth)
            val top = box.top.coerceIn(0f, canvas.height - badgeHeight)
            badge.color = color
            canvas.drawRoundRect(RectF(left, top, left + badgeWidth, top + badgeHeight), padding, padding, badge)
            canvas.drawText(text, left + padding, top + padding - label.ascent(), label)
        }
    }
}
