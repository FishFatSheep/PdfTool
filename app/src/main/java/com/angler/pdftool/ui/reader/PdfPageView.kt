package com.angler.pdftool.ui.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs
import kotlin.math.min

/**
 * 单页 PDF 显示视图：支持双指缩放、拖动、双击放大、左右滑动翻页。
 *
 * 只在 scale ≈ 1 时允许滑动翻页，放大后滑动是平移，避免误翻页。
 */
class PdfPageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var bitmap: Bitmap? = null
    private val drawMatrix = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    var onSwipeLeft: (() -> Unit)? = null
    var onSwipeRight: (() -> Unit)? = null
    var onSingleTap: (() -> Unit)? = null

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var lastX = 0f
    private var lastY = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                drawMatrix.postScale(detector.scaleFactor, detector.scaleFactor, detector.focusX, detector.focusY)
                clamp()
                invalidate()
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float,
            ): Boolean {
                if (e1 == null) return false
                if (currentScale() > 1.05f) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (abs(dx) > 70f && abs(dx) > abs(dy) * 1.4f) {
                    if (dx < 0) onSwipeLeft?.invoke() else onSwipeRight?.invoke()
                    return true
                }
                return false
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTap?.invoke()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val target = if (currentScale() > 1.05f) 1f else 2.5f
                val cur = currentScale()
                if (cur <= 0f) return false
                drawMatrix.postScale(target / cur, target / cur, e.x, e.y)
                clamp()
                invalidate()
                return true
            }
        }
    )

    /** 设置当前页位图（位图所有权归调用方，本视图不回收） */
    fun setPageBitmap(bmp: Bitmap) {
        bitmap = bmp
        resetToFit()
    }

    fun clearPage() {
        bitmap = null
        invalidate()
    }

    private fun baseScale(): Float {
        val b = bitmap ?: return 1f
        if (width == 0 || height == 0) return 1f
        return min(width.toFloat() / b.width, height.toFloat() / b.height)
    }

    private fun currentScale(): Float {
        val v = FloatArray(9)
        drawMatrix.getValues(v)
        return v[Matrix.MSCALE_X]
    }

    private fun resetToFit() {
        val b = bitmap ?: return
        if (width == 0 || height == 0) return
        val s = baseScale()
        drawMatrix.reset()
        drawMatrix.postScale(s, s)
        drawMatrix.postTranslate(
            (width - b.width * s) / 2f,
            (height - b.height * s) / 2f,
        )
        invalidate()
    }

    /** 把缩放/平移限制在合理范围，避免图片被拖出屏幕 */
    private fun clamp() {
        val b = bitmap ?: return
        if (width == 0 || height == 0) return
        val minS = baseScale()
        val maxS = minS * 5f
        val v = FloatArray(9)
        drawMatrix.getValues(v)
        var s = v[Matrix.MSCALE_X]
        if (s < minS || s > maxS) {
            val target = s.coerceIn(minS, maxS)
            drawMatrix.postScale(target / s, target / s, width / 2f, height / 2f)
            drawMatrix.getValues(v)
            s = v[Matrix.MSCALE_X]
        }

        val w = b.width * s
        val h = b.height * s
        val left = v[Matrix.MTRANS_X]
        val top = v[Matrix.MTRANS_Y]

        var dx = 0f
        if (w <= width) {
            dx = (width - w) / 2f - left
        } else {
            if (left > 0) dx = -left
            else if (left + w < width) dx = width - (left + w)
        }

        var dy = 0f
        if (h <= height) {
            dy = (height - h) / 2f - top
        } else {
            if (top > 0) dy = -top
            else if (top + h < height) dy = height - (top + h)
        }

        if (dx != 0f || dy != 0f) drawMatrix.postTranslate(dx, dy)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resetToFit()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val b = bitmap ?: return
        canvas.drawBitmap(b, drawMatrix, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                lastX = event.x
                lastY = event.y
            }

            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(activePointerId)
                if (idx >= 0) {
                    val x = event.getX(idx)
                    val y = event.getY(idx)
                    if (!scaleDetector.isInProgress && currentScale() > 1.05f) {
                        drawMatrix.postTranslate(x - lastX, y - lastY)
                        clamp()
                        invalidate()
                    }
                    lastX = x
                    lastY = y
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}