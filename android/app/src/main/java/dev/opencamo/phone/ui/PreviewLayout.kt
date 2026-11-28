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

    /** Exact size of the camera buffer; the child is laid out at this size (1:1, no scaling). */
    var bufferWidth: Int = 4
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    var bufferHeight: Int = 3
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
        // The child is measured exactly at the buffer size: TextureView then draws 1:1 and can
        // never stretch the image. Rotation is a pure view transform.
        val layoutWidth = bufferWidth
        val layoutHeight = bufferHeight
        val visualWidth = (if (swap) bufferHeight else bufferWidth).toFloat()
        val visualHeight = (if (swap) bufferWidth else bufferHeight).toFloat()
        imageRect.set(
            (width - visualWidth) / 2f,
            (height - visualHeight) / 2f,
            (width + visualWidth) / 2f,
            (height + visualHeight) / 2f,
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

}
