package dev.opencamo.phone.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View

/** Transient focus reticle drawn where the user tapped the preview. */
class FocusRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = 0xFFFFC107.toInt()
    }
    private var centerX = 0f
    private var centerY = 0f
    private var shownAt = 0L

    fun show(x: Float, y: Float) {
        centerX = x
        centerY = y
        shownAt = SystemClock.elapsedRealtime()
        invalidate()
        postDelayed({ invalidate() }, VISIBLE_MS)
    }

    override fun onDraw(canvas: Canvas) {
        val age = SystemClock.elapsedRealtime() - shownAt
        if (shownAt == 0L || age > VISIBLE_MS) return
        val radius = 42f
        val alpha = ((1f - age.toFloat() / VISIBLE_MS) * 255).toInt().coerceIn(0, 255)
        ring.alpha = alpha
        canvas.drawOval(
            RectF(centerX - radius, centerY - radius, centerX + radius, centerY + radius),
            ring,
        )
    }

    private companion object {
        const val VISIBLE_MS = 900L
    }
}
