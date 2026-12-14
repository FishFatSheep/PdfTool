package com.angler.pdftool.ui.ink

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * HSV 色盘：外圈色相环 + 内接 SV 方块。
 *
 * - 点/拖外环 → 改色相
 * - 点/拖内方块 → 改饱和度（横）与明度（纵）
 */
class HsvPickerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var onColorChanged: ((Int) -> Unit)? = null

    private var hue = 0f          // 0..360
    private var sat = 1f          // 0..1
    private var value = 1f        // 0..1

    private val density = resources.displayMetrics.density

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val squareBasePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val squareOverlayPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val indicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        color = Color.WHITE
    }
    private val indicatorShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f * density
        color = 0x66000000
    }

    private var cx = 0f
    private var cy = 0f
    private var outerR = 0f
    private var innerR = 0f
    private val square = RectF()

    init {
        // 默认纯红
        setHsv(0f, 1f, 1f, notify = false)
    }

    fun currentColor(): Int = Color.HSVToColor(floatArrayOf(hue, sat, value))

    fun setHsv(h: Float, s: Float, v: Float, notify: Boolean = true) {
        hue = ((h % 360f) + 360f) % 360f
        sat = s.coerceIn(0f, 1f)
        value = v.coerceIn(0f, 1f)
        updateShaders()
        invalidate()
        if (notify) onColorChanged?.invoke(currentColor())
    }

    fun setColor(argb: Int, notify: Boolean = false) {
        val hsv = FloatArray(3)
        Color.colorToHSV(argb, hsv)
        setHsv(hsv[0], hsv[1], hsv[2], notify)
    }

    // ---------------------------------------------------------------- 尺寸

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val size = min(w, h).toFloat()
        cx = w / 2f
        cy = h / 2f
        outerR = size / 2f - 6f * density
        val ringWidth = 20f * density
        innerR = outerR - ringWidth
        ringPaint.strokeWidth = ringWidth

        val side = innerR * sqrt(2f) * 0.94f
        square.set(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f)
        updateShaders()
    }

    private fun updateShaders() {
        if (outerR <= 0f) return

        ringPaint.shader = SweepGradient(
            cx, cy,
            intArrayOf(
                Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN,
                Color.BLUE, Color.MAGENTA, Color.RED,
            ),
            null,
        )

        val hueColor = Color.HSVToColor(floatArrayOf(hue, 1f, 1f))
        squareBasePaint.shader = LinearGradient(
            square.left, square.top, square.right, square.top,
            Color.WHITE, hueColor, Shader.TileMode.CLAMP,
        )
        squareOverlayPaint.shader = LinearGradient(
            square.left, square.top, square.left, square.bottom,
            Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP,
        )
    }

    // ---------------------------------------------------------------- 绘制

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (outerR <= 0f) return

        // 外环
        canvas.drawCircle(cx, cy, (outerR + innerR) / 2f, ringPaint)

        // 色相指示点
        val midR = (outerR + innerR) / 2f
        val rad = Math.toRadians(hue.toDouble())
        drawIndicator(canvas, (cx + cos(rad) * midR).toFloat(), (cy + sin(rad) * midR).toFloat())

        // SV 方块
        canvas.drawRect(square, squareBasePaint)
        canvas.drawRect(square, squareOverlayPaint)
        val px = square.left + sat * square.width()
        val py = square.top + (1f - value) * square.height()
        drawIndicator(canvas, px, py)
    }

    private fun drawIndicator(canvas: Canvas, x: Float, y: Float) {
        val r = 8f * density
        canvas.drawCircle(x, y, r, indicatorShadow)
        canvas.drawCircle(x, y, r, indicatorPaint)
    }

    // ---------------------------------------------------------------- 触摸

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                handle(event.x, event.y)
                return true
            }
        }
        return true
    }

    private fun handle(x: Float, y: Float) {
        if (outerR <= 0f) return
        val dx = x - cx
        val dy = y - cy
        val dist = hypot(dx, dy)

        when {
            // 外环：改色相
            dist in innerR..(outerR + 12f * density) -> {
                var deg = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat()
                if (deg < 0) deg += 360f
                setHsv(deg, sat, value)
            }
            // 内方块：改 S/V
            square.contains(x, y) -> {
                val s = ((x - square.left) / square.width()).coerceIn(0f, 1f)
                val v = (1f - (y - square.top) / square.height()).coerceIn(0f, 1f)
                setHsv(hue, s, v)
            }
            // 环内但方块外：按角度改色相，按半径粗调明度
            dist < innerR -> {
                var deg = Math.toDegrees(atan2(dy, dx).toDouble()).toFloat()
                if (deg < 0) deg += 360f
                setHsv(deg, sat, value)
            }
        }
    }
}