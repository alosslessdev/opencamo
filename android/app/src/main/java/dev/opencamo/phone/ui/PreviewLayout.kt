package dev.opencamo.phone.ui

import android.content.Context
import android.graphics.RectF
import android.util.AttributeSet
import android.widget.FrameLayout

/**
 * Full-bleed camera preview container, in the style of a camera app.
 *
 * The first child (the TextureView) is laid out at the sensor aspect and rotated as a view, then
 * fitted inside the container: proportions are never changed and the whole frame stays visible
 * (letterboxed). Later children (focus ring) fill the container unrotated.
 */
class PreviewLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    /** Upright image bounds inside this container, used to map taps to image coordinates. */
    private val imageRect = RectF()

    fun imageBounds(): RectF = imageRect

    /** Width / height of the camera buffer (sensor orientation). */
    var imageAspect: Float = DEFAULT_IMAGE_ASPECT
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    /** Clockwise rotation needed to make the image upright. */
    var childRotation: Int = 0
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(width, height)

        val swap = childRotation % 180 != 0
        // Upright aspect (width/height) of the image.
        val displayWidthAspect = if (swap) 1f / imageAspect else imageAspect
        val displayHeightPx = minOf(height.toFloat(), width / displayWidthAspect)
        val displayWidthPx = (displayHeightPx * displayWidthAspect)
        // The child keeps the sensor aspect; swap its layout dimensions when the view is rotated.
        val layoutWidth = (if (swap) displayHeightPx else displayWidthPx).toInt()
        val layoutHeight = (if (swap) displayWidthPx else displayHeightPx).toInt()
        imageRect.set(
            (width - displayWidthPx) / 2f,
            (height - displayHeightPx) / 2f,
            (width + displayWidthPx) / 2f,
            (height + displayHeightPx) / 2f,
        )

        for (index in 0 until childCount) {
            if (index == 0) {
                getChildAt(index).measure(
                    MeasureSpec.makeMeasureSpec(layoutWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(layoutHeight, MeasureSpec.EXACTLY),
                )
            } else {
                getChildAt(index).measure(
                    MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
                )
            }
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val width = right - left
        val height = bottom - top
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            val childLeft = (width - child.measuredWidth) / 2
            val childTop = (height - child.measuredHeight) / 2
            child.layout(
                childLeft,
                childTop,
                childLeft + child.measuredWidth,
                childTop + child.measuredHeight,
            )
            child.rotation = if (index == 0) childRotation.toFloat() else 0f
        }
    }

    private companion object {
        const val DEFAULT_IMAGE_ASPECT = 4f / 3f
    }
}
