package dev.opencamo.phone.server

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream

/**
 * Renders a snapshot for humans and VLMs: optional coordinate grid (0..1 on both axes) drawn over
 * the frame, so a model can read off where to focus and then call `/v1/focus?x=&y=`.
 */
object SnapshotRenderer {

    private const val GRID_STEPS = 10
    private const val JPEG_QUALITY = 85

    fun render(jpeg: ByteArray, grid: Boolean, maxWidth: Int): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return jpeg

        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, maxWidth)
        }
        var bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: return jpeg
        if (maxWidth in 1 until bitmap.width) {
            val scaled = Bitmap.createScaledBitmap(
                bitmap,
                maxWidth,
                (bitmap.height.toLong() * maxWidth / bitmap.width).toInt().coerceAtLeast(1),
                true,
            )
            if (scaled !== bitmap) bitmap.recycle()
            bitmap = scaled
        }
        if (grid) {
            val drawn = bitmap.copy(Bitmap.Config.ARGB_8888, true)
            bitmap.recycle()
            bitmap = drawn ?: return jpeg
            drawGrid(bitmap)
        }
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
        bitmap.recycle()
        return output.toByteArray()
    }

    private fun sampleSize(width: Int, maxWidth: Int): Int {
        if (maxWidth <= 0) return 1
        var sample = 1
        while (width / sample > maxWidth * 2) sample *= 2
        return sample
    }

    private fun drawGrid(bitmap: Bitmap) {
        val canvas = Canvas(bitmap)
        val width = bitmap.width.toFloat()
        val height = bitmap.height.toFloat()
        val thin = Paint().apply {
            color = Color.argb(90, 255, 255, 255)
            strokeWidth = (minOf(width, height) * 0.002f).coerceAtLeast(1f)
        }
        val thick = Paint().apply {
            color = Color.argb(170, 255, 120, 0)
            strokeWidth = (minOf(width, height) * 0.004f).coerceAtLeast(2f)
        }
        for (i in 0..GRID_STEPS) {
            val t = i.toFloat() / GRID_STEPS
            val paint = if (i == GRID_STEPS / 2) thick else thin
            canvas.drawLine(width * t, 0f, width * t, height, paint)
            canvas.drawLine(0f, height * t, width, height * t, paint)
        }

        val textSize = (minOf(width, height) * 0.03f).coerceAtLeast(10f)
        val label = Paint().apply {
            color = Color.WHITE
            this.textSize = textSize
            isAntiAlias = true
            style = Paint.Style.FILL
        }
        val outline = Paint(label).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = textSize * 0.18f
        }
        val margin = textSize * 0.35f
        for (i in 0..GRID_STEPS) {
            val t = i.toFloat() / GRID_STEPS
            val xLabel = "%.1f".format(t)
            val xPos = (width * t).coerceIn(0f, width - textSize * 2.2f)
            canvas.drawText(xLabel, xPos, textSize + margin, outline)
            canvas.drawText(xLabel, xPos, textSize + margin, label)
            val yPos = (height * t).coerceIn(textSize, height - margin)
            canvas.drawText(xLabel, margin, yPos, outline)
            canvas.drawText(xLabel, margin, yPos, label)
        }
        val hint = "focus: GET /v1/focus?x=<0..1>&y=<0..1>"
        canvas.drawText(hint, margin, height - margin, outline)
        canvas.drawText(hint, margin, height - margin, label)
        canvas.drawRect(Rect(0, 0, bitmap.width, bitmap.height), Paint().apply {
            color = Color.argb(120, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = thin.strokeWidth
        })
    }
}
