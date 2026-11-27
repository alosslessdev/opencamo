package dev.opencamo.phone.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout

/**
 * FrameLayout that keeps a fixed height/width ratio so the camera preview and the tap-to-focus
 * coordinate mapping line up exactly with the streamed image.
 */
class AspectFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    /** height / width */
    var aspect: Float = DEFAULT_ASPECT
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availableWidth = MeasureSpec.getSize(widthMeasureSpec)
        val maxHeight = (resources.displayMetrics.heightPixels * MAX_SCREEN_FRACTION).toInt()
        var width = availableWidth
        var height = (width * aspect).toInt()
        if (height > maxHeight) {
            // Letterbox instead of pushing the controls off-screen.
            height = maxHeight
            width = (height / aspect).toInt()
        }
        val exactWidth = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
        val exactHeight = MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
        for (index in 0 until childCount) {
            getChildAt(index).measure(exactWidth, exactHeight)
        }
        setMeasuredDimension(width, height)
    }

    private companion object {
        const val DEFAULT_ASPECT = 3f / 4f
        const val MAX_SCREEN_FRACTION = 0.55f
    }
}
