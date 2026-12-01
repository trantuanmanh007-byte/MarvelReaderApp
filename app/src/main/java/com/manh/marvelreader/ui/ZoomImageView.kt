package com.manh.marvelreader.ui

import android.content.Context
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

/**
 * ImageView hỗ trợ nhấn đúp (Double-Tap) để phóng to 2.2x khi đọc chữ nhỏ trong comic
 * và giữ mượt thao tác cuộn trong RecyclerView.
 */
class ZoomImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    private val matrixZoom = Matrix()
    private var currentScale = 1f
    private val minScale = 1f
    private val maxScale = 3f
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                val target = (currentScale * factor).coerceIn(minScale, maxScale)
                val appliedFactor = target / currentScale
                currentScale = target
                scaleType = ScaleType.MATRIX
                matrixZoom.postScale(appliedFactor, appliedFactor, detector.focusX, detector.focusY)
                imageMatrix = matrixZoom
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (currentScale > 1.1f) {
                    resetZoom()
                } else {
                    currentScale = 2.2f
                    scaleType = ScaleType.MATRIX
                    matrixZoom.reset()
                    drawable?.let { d ->
                        val baseScale = width.toFloat() / d.intrinsicWidth.coerceAtLeast(1)
                        matrixZoom.postScale(baseScale, baseScale)
                        matrixZoom.postScale(currentScale, currentScale, e.x, e.y)
                        imageMatrix = matrixZoom
                    }
                }
                return true
            }
        }
    )

    fun resetZoom() {
        currentScale = 1f
        matrixZoom.reset()
        scaleType = ScaleType.FIT_CENTER
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        if (currentScale > 1.05f) {
            parent?.requestDisallowInterceptTouchEvent(true)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouchX = event.x
                    lastTouchY = event.y
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!scaleDetector.isInProgress) {
                        val dx = event.x - lastTouchX
                        val dy = event.y - lastTouchY
                        matrixZoom.postTranslate(dx, dy)
                        imageMatrix = matrixZoom
                        lastTouchX = event.x
                        lastTouchY = event.y
                    }
                }
            }
            return true
        } else {
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        return super.onTouchEvent(event)
    }
}
