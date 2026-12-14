package com.angler.pdftool.ui.ink

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import com.angler.pdftool.core.image.ImageDecoder
import com.angler.pdftool.core.ink.InkStroke
import com.angler.pdftool.core.ink.InkTool
import com.angler.pdftool.core.ink.NormPoint
import com.angler.pdftool.core.ink.PageInk
import com.angler.pdftool.core.ink.Sticker
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin

/**
 * 涂鸦画布。
 *
 * ## 坐标
 * 标注一律存**归一化坐标**（0..1，相对页面显示区域），与缩放/设备无关。
 *
 * ## 视口
 * `viewScale`/`viewTx`/`viewTy` 描述画布缩放与平移：
 * - `fitRect`    1 倍时页面在视图中的等比居中矩形
 * - `screenRect` fitRect 经缩放平移后的实际绘制矩形
 *
 * 双指 → 缩放 + 平移；单指 → 绘制 / 擦除 / 拖贴图；**双击 → 复位缩放**。
 *
 * ## 贴图
 * 选中后画**动态黑白交替虚线框** + 右上角按钮；
 * 长按按钮进入调整模式：拖动方向 = 旋转（5° 步进），拖动距离 = 缩放（对角线 6dp 一档）。
 */
class InkCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    // ---------------------------------------------------------------- 数据

    private var pageBitmap: Bitmap? = null
    private var ink: PageInk = PageInk()

    var tool: InkTool = InkTool.PEN
    var strokeColor: Int = Color.BLACK
    var strokeWidthNorm: Float = 0.006f
    var eraserDiameterPx: Float = 40f

    // 回调
    var onStrokeFinished: ((InkStroke) -> Unit)? = null
    var onEraseBegin: (() -> Unit)? = null
    var onEraseAt: ((NormPoint, Float) -> Unit)? = null
    var onEraseEnd: (() -> Unit)? = null
    var onStickerChanged: ((Sticker, Sticker) -> Unit)? = null
    var onSelectionChanged: ((Sticker?) -> Unit)? = null

    // ---------------------------------------------------------------- 视口

    private var viewScale = 1f
    private var viewTx = 0f
    private var viewTy = 0f
    private val fitRect = RectF()
    private val screenRect = RectF()

    private var transforming = false
    private var initialSpan = 0f
    private var initialScale = 1f
    private var initialTx = 0f
    private var initialTy = 0f
    private var initialFocusX = 0f
    private var initialFocusY = 0f
    /** 双指手势结束后，等所有手指抬起前不再响应单指操作 */
    private var ignoreTouch = false

    // ---------------------------------------------------------------- 画笔

    private val density = resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val stickerPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    private val cursorWhite = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFFFFFFFF.toInt()
    }
    private val cursorBlack = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xCC000000.toInt()
        pathEffect = DashPathEffect(floatArrayOf(8f, 8f), 0f)
    }

    /** 选中框：黑实线打底 + 白虚线覆盖；虚线相位做动画 = 黑白交替流动 */
    private val borderBlack = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF000000.toInt()
        strokeWidth = 1.5f * density
    }
    private val borderWhite = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFFFFFFFF.toInt()
        strokeWidth = 1.5f * density
    }

    private var dashPhase = 0f
    private var dashAnimator: ValueAnimator? = null

    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xCC1E1E1E.toInt()
    }
    private val handleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFFFFFFFF.toInt()
        strokeWidth = 2f * density
    }
    private val handleIcon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFFFFFFFF.toInt()
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
    }

    // ---------------------------------------------------------------- 绘制中的笔画 / 点

    private var drawing = false
    private var currentPoints = ArrayList<NormPoint>(256)
    private val currentPath = Path()

    private var downScreenX = 0f
    private var downScreenY = 0f

    /** 单点笔画延迟提交（给双击留取消窗口） */
    private var pendingDot: InkStroke? = null
    private val pendingDotCommit = Runnable { commitPendingDot() }

    /** 双击检测 */
    private var lastTapTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    // ---------------------------------------------------------------- 橡皮

    private var eraserTouchX = 0f
    private var eraserTouchY = 0f
    private var eraserTouching = false

    // ---------------------------------------------------------------- 贴图选中 / 调整

    private var selIndex = -1

    private var dragStartSticker: Sticker? = null
    private var dragDx = 0f
    private var dragDy = 0f

    private var handlePressed = false
    private var adjusting = false
    private var adjustStart: Sticker? = null
    private var adjustStartAngle = 0f
    private var adjustStartDist = 1f
    private var adjustStartRotation = 0f
    private var adjustStartW = 0f
    private var adjustStartH = 0f

    private val longPressRunnable = Runnable { startAdjust() }

    private val stickerCache = HashMap<String, Bitmap?>()

    companion object {
        const val MAX_SCALE = 6f
        private const val LONG_PRESS_MS = 260L
        private const val DOUBLE_TAP_MS = 300L
        private const val DOUBLE_TAP_SLOP_DP = 60f
        private const val DOT_COMMIT_DELAY_MS = 280L
        /** 旋转吸附步进（度） */
        private const val ROTATE_STEP_DEG = 5f
        /** 缩放：贴图对角线每变化这么多 dp 才进一档 */
        private const val SCALE_DIAGONAL_STEP_DP = 6f
        private const val DASH_LEN_DP = 4f
    }

    // ================================================================ 数据接口

    fun setPage(bitmap: Bitmap?, pageInk: PageInk) {
        pageBitmap = bitmap
        ink = pageInk
        selIndex = -1
        onSelectionChanged?.invoke(null)
        updateDashAnimation()
        currentPoints.clear()
        currentPath.reset()
        drawing = false
        eraserTouching = false
        updateFitRect()
        updateScreenRect()
        invalidate()
    }

    fun setInk(pageInk: PageInk) {
        if (pageInk !== ink) {
            selIndex = -1
            updateDashAnimation()
        }
        ink = pageInk
        invalidate()
    }

    fun clearSelection() {
        selIndex = -1
        updateDashAnimation()
        onSelectionChanged?.invoke(null)
        invalidate()
    }

    fun currentSelection(): Sticker? = selectedSticker()

    fun clearStickerCache() = stickerCache.clear()

    /** 复位缩放与平移 */
    fun resetZoom() {
        viewScale = 1f
        viewTx = 0f
        viewTy = 0f
        updateScreenRect()
        invalidate()
    }

    fun zoomScale(): Float = viewScale

    /** 页面显示宽高比（宽 / 高），用于贴图按原始比例插入 */
    fun pageDisplayAspect(): Float =
        if (screenRect.height() > 0f) screenRect.width() / screenRect.height() else 1f

    /** 仅用于测试：当前页面在视图中的屏幕矩形 */
    fun pageScreenRectForTest(): RectF = RectF(screenRect)

    /** 仅用于测试：把归一化点换算成屏幕坐标 */
    fun normToScreenForTest(x: Float, y: Float): PointF = PointF(nx(x), ny(y))

    /** 仅用于测试：屏幕坐标 → 归一化 */
    fun screenToNormForTest(x: Float, y: Float): NormPoint = toNorm(x, y)

    private fun selectedSticker(): Sticker? =
        if (selIndex in ink.stickers.indices) ink.stickers[selIndex] else null

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopDashAnimation()
        handler.removeCallbacks(pendingDotCommit)
        handler.removeCallbacks(longPressRunnable)
    }

    // ================================================================ 虚线动画

    private fun updateDashAnimation() {
        if (selIndex in ink.stickers.indices) startDashAnimation() else stopDashAnimation()
    }

    private fun startDashAnimation() {
        if (dashAnimator != null) return
        val cycle = DASH_LEN_DP * 2f * density   // 段长 + 间隔
        dashAnimator = ValueAnimator.ofFloat(0f, cycle).apply {
            duration = 600
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                dashPhase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopDashAnimation() {
        dashAnimator?.cancel()
        dashAnimator = null
        dashPhase = 0f
        invalidate()
    }

    // ================================================================ 视口计算

    private fun updateFitRect() {
        val bmp = pageBitmap ?: return
        if (width == 0 || height == 0) return
        val s = min(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        val w = bmp.width * s
        val h = bmp.height * s
        fitRect.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
    }

    private fun updateScreenRect() {
        if (fitRect.isEmpty) return
        val cx = width / 2f
        val cy = height / 2f
        fun tx(x: Float) = cx + (x - cx) * viewScale + viewTx
        fun ty(y: Float) = cy + (y - cy) * viewScale + viewTy
        screenRect.set(
            tx(fitRect.left), ty(fitRect.top),
            tx(fitRect.right), ty(fitRect.bottom),
        )
    }

    private fun clampPan() {
        if (viewScale <= 1.0001f) {
            viewScale = 1f
            viewTx = 0f
            viewTy = 0f
            return
        }
        updateScreenRect()
        val minVisible = 0.25f * min(width.toFloat(), height.toFloat())
        var dx = 0f
        var dy = 0f
        if (screenRect.right < minVisible) dx = minVisible - screenRect.right
        if (screenRect.left > width - minVisible) dx = (width - minVisible) - screenRect.left
        if (screenRect.bottom < minVisible) dy = minVisible - screenRect.bottom
        if (screenRect.top > height - minVisible) dy = (height - minVisible) - screenRect.top
        viewTx += dx
        viewTy += dy
        updateScreenRect()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateFitRect()
        updateScreenRect()
    }

    // ================================================================ 坐标换算

    private fun screenToFit(x: Float, y: Float): PointF {
        val cx = width / 2f
        val cy = height / 2f
        val fx = cx + (x - viewTx - cx) / viewScale
        val fy = cy + (y - viewTy - cy) / viewScale
        return PointF(fx, fy)
    }

    private fun toNorm(x: Float, y: Float): NormPoint {
        if (fitRect.width() <= 0f) return NormPoint(0f, 0f)
        val f = screenToFit(x, y)
        return NormPoint(
            ((f.x - fitRect.left) / fitRect.width()).coerceIn(0f, 1f),
            ((f.y - fitRect.top) / fitRect.height()).coerceIn(0f, 1f),
        )
    }

    private fun nx(v: Float) = screenRect.left + v * screenRect.width()
    private fun ny(v: Float) = screenRect.top + v * screenRect.height()

    private fun insidePage(x: Float, y: Float) = screenRect.contains(x, y)

    // ================================================================ 绘制

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(0xFF303030.toInt())

        pageBitmap?.let { canvas.drawBitmap(it, null, screenRect, stickerPaint) }
        if (pageBitmap == null) return

        for (s in ink.strokes) drawStroke(canvas, s)

        if (drawing && currentPoints.size > 1) {
            setupStrokePaint(strokeColor, alphaOf(tool), strokeWidthNorm)
            canvas.drawPath(currentPath, strokePaint)
        }
        // 待提交的单点（先画出来，视觉上不延迟）
        pendingDot?.let { drawStroke(canvas, it) }

        for (i in ink.stickers.indices) drawSticker(canvas, ink.stickers[i], i == selIndex)

        if (eraserTouching) {
            val r = eraserDiameterPx / 2f
            cursorWhite.strokeWidth = 2f * density
            cursorBlack.strokeWidth = 1.5f * density
            canvas.drawCircle(eraserTouchX, eraserTouchY, r, cursorWhite)
            canvas.drawCircle(eraserTouchX, eraserTouchY, r, cursorBlack)
        }
    }

    private fun alphaOf(t: InkTool) = when (t) {
        InkTool.MARKER -> 0.6f
        InkTool.HIGHLIGHTER -> 0.35f
        else -> 1f
    }

    private fun applyAlpha(argb: Int, alpha: Float): Int {
        val a = ((argb ushr 24) and 0xFF) * alpha
        return (a.toInt() and 0xFF shl 24) or (argb and 0x00FFFFFF)
    }

    private fun setupStrokePaint(color: Int, alpha: Float, widthNorm: Float) {
        strokePaint.reset()
        strokePaint.isAntiAlias = true
        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeJoin = Paint.Join.ROUND
        strokePaint.color = applyAlpha(color, alpha)
        strokePaint.strokeWidth = max(widthNorm * screenRect.width(), 1.5f)
    }

    private fun drawStroke(canvas: Canvas, s: InkStroke) {
        if (s.points.isEmpty()) return
        val path = Path()
        val p0 = s.points[0]
        path.moveTo(nx(p0.x), ny(p0.y))
        if (s.points.size == 1) {
            path.lineTo(nx(p0.x) + 0.5f, ny(p0.y))
        } else {
            for (i in 1 until s.points.size) {
                val p = s.points[i]
                path.lineTo(nx(p.x), ny(p.y))
            }
        }
        setupStrokePaint(s.colorArgb, s.alpha, s.widthNorm)
        canvas.drawPath(path, strokePaint)
    }

    // ---------------------------------------------------------------- 贴图绘制

    private fun stickerRect(s: Sticker): RectF {
        val w = s.wNorm * screenRect.width()
        val h = s.hNorm * screenRect.height()
        val cx = nx(s.cx)
        val cy = ny(s.cy)
        return RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
    }

    private fun stickerCenter(s: Sticker) = PointF(nx(s.cx), ny(s.cy))

    private fun handleRadius() = 14f * density

    private fun handleCenter(s: Sticker): PointF {
        val r = stickerRect(s)
        val c = stickerCenter(s)
        val hw = r.width() / 2f
        val hh = r.height() / 2f
        val rad = Math.toRadians(s.rotationDeg.toDouble())
        val lx = hw
        val ly = -hh
        val x = c.x + (lx * cos(rad) - ly * sin(rad)).toFloat()
        val y = c.y + (lx * sin(rad) + ly * cos(rad)).toFloat()
        return PointF(x, y)
    }

    private fun drawSticker(canvas: Canvas, s: Sticker, selected: Boolean) {
        val bmp = stickerCache.getOrPut(s.file.absolutePath) {
            ImageDecoder.decode(s.file, maxEdgePx = 1024, applyExif = true).bitmap
        } ?: return

        val rect = stickerRect(s)
        val c = stickerCenter(s)

        canvas.save()
        canvas.rotate(s.rotationDeg, c.x, c.y)
        canvas.drawBitmap(bmp, null, rect, stickerPaint)
        if (selected) {
            canvas.drawRect(rect, borderBlack)
            borderWhite.pathEffect = DashPathEffect(
                floatArrayOf(DASH_LEN_DP * density, DASH_LEN_DP * density),
                dashPhase,
            )
            canvas.drawRect(rect, borderWhite)
        }
        canvas.restore()

        if (selected) drawHandle(canvas, s)
    }

    private fun drawHandle(canvas: Canvas, s: Sticker) {
        val h = handleCenter(s)
        val r = handleRadius()
        canvas.drawCircle(h.x, h.y, r, handleFill)
        canvas.drawCircle(h.x, h.y, r, handleStroke)

        val k = r * 0.42f
        canvas.drawLine(h.x - k, h.y - k, h.x + k, h.y + k, handleIcon)
        canvas.drawLine(h.x - k, h.y - k, h.x - k * 0.15f, h.y - k, handleIcon)
        canvas.drawLine(h.x - k, h.y - k, h.x - k, h.y - k * 0.15f, handleIcon)
        canvas.drawLine(h.x + k, h.y + k, h.x + k * 0.15f, h.y + k, handleIcon)
        canvas.drawLine(h.x + k, h.y + k, h.x + k, h.y + k * 0.15f, handleIcon)
    }

    private fun hitStickerNorm(p: NormPoint): Int {
        for (i in ink.stickers.indices.reversed()) {
            val s = ink.stickers[i]
            val dx = p.x - s.cx
            val dy = p.y - s.cy
            val rad = Math.toRadians(-s.rotationDeg.toDouble())
            val lx = dx * cos(rad) - dy * sin(rad)
            val ly = dx * sin(rad) + dy * cos(rad)
            if (abs(lx) <= s.wNorm / 2 && abs(ly) <= s.hNorm / 2) return i
        }
        return -1
    }

    // ================================================================ 触摸

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (pageBitmap == null) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 新手势开始：解除上一轮双指手势的屏蔽
                ignoreTouch = false
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    beginTransform(event)
                    return true
                }
            }

            MotionEvent.ACTION_MOVE -> if (transforming) {
                updateTransform(event)
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // 关键：中途松一根手指就结束变换，否则 span 归零会把缩放钳回 1 倍
                if (transforming && event.pointerCount <= 2) {
                    transforming = false
                    initialSpan = 0f
                    ignoreTouch = true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (transforming) {
                    transforming = false
                    initialSpan = 0f
                    ignoreTouch = true
                }
            }
        }

        if (ignoreTouch) return true

        // 双击复位：任何工具、任何缩放状态都生效
        if (event.actionMasked == MotionEvent.ACTION_DOWN && isDoubleTap(event.x, event.y)) {
            cancelPendingDot()
            if (drawing) cancelStroke()
            handler.removeCallbacks(longPressRunnable)
            handlePressed = false
            lastTapTime = 0L
            resetZoom()
            return true
        }

        if (tool == InkTool.SELECT) return handleSelect(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!insidePage(event.x, event.y)) return false
                downScreenX = event.x
                downScreenY = event.y
                if (tool == InkTool.ERASER) {
                    eraserTouching = true
                    eraserTouchX = event.x
                    eraserTouchY = event.y
                    onEraseBegin?.invoke()
                    eraseAt(event.x, event.y)
                    invalidate()
                    return true
                }
                startStroke(event.x, event.y)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (tool == InkTool.ERASER) {
                    if (!eraserTouching) return false
                    for (h in 0 until event.historySize) {
                        eraseAt(event.getHistoricalX(0, h), event.getHistoricalY(0, h))
                    }
                    eraseAt(event.x, event.y)
                    eraserTouchX = event.x
                    eraserTouchY = event.y
                    invalidate()
                    return true
                }
                if (!drawing) return false
                for (h in 0 until event.historySize) {
                    addPoint(event.getHistoricalX(0, h), event.getHistoricalY(0, h))
                }
                addPoint(event.x, event.y)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (drawing) finishStroke()
                if (eraserTouching) {
                    eraserTouching = false
                    onEraseEnd?.invoke()
                    invalidate()
                }
                recordTapIfAny(event.x, event.y)
                return true
            }
        }
        return false
    }

    // ---------------------------------------------------------------- 双击

    private fun isDoubleTap(x: Float, y: Float): Boolean {
        if (lastTapTime == 0L) return false
        val dt = System.currentTimeMillis() - lastTapTime
        if (dt > DOUBLE_TAP_MS) return false
        return hypot(x - lastTapX, y - lastTapY) <= DOUBLE_TAP_SLOP_DP * density
    }

    /** 抬起时若几乎没移动，记成一次「有效点击」供双击判定 */
    private fun recordTapIfAny(x: Float, y: Float) {
        val moved = hypot(x - downScreenX, y - downScreenY)
        if (moved <= 12f * density) {
            lastTapTime = System.currentTimeMillis()
            lastTapX = x
            lastTapY = y
        }
    }

    // ---------------------------------------------------------------- 双指变换

    private fun span(e: MotionEvent): Float {
        if (e.pointerCount < 2) return 0f
        val dx = e.getX(0) - e.getX(1)
        val dy = e.getY(0) - e.getY(1)
        return hypot(dx, dy)
    }

    private fun focus(e: MotionEvent): PointF {
        var sx = 0f
        var sy = 0f
        for (i in 0 until e.pointerCount) {
            sx += e.getX(i)
            sy += e.getY(i)
        }
        return PointF(sx / e.pointerCount, sy / e.pointerCount)
    }

    private fun beginTransform(e: MotionEvent) {
        if (drawing) {
            if (currentPoints.size >= 3) finishStroke() else cancelStroke()
        }
        drawing = false
        if (tool == InkTool.SELECT) {
            handler.removeCallbacks(longPressRunnable)
            if (adjusting) {
                commitAdjust()
                adjusting = false
            }
            handlePressed = false
        }

        transforming = true
        initialSpan = span(e)
        initialScale = viewScale
        initialTx = viewTx
        initialTy = viewTy
        val f = focus(e)
        initialFocusX = f.x
        initialFocusY = f.y
    }

    private fun updateTransform(e: MotionEvent) {
        // 防御：只剩一根手指时绝不能继续算缩放（否则 span=0 → 钳回 1 倍）
        if (e.pointerCount < 2) return
        if (initialSpan < 1f) return
        val sp = span(e)
        if (sp < 1f) return

        val newScale = (initialScale * (sp / initialSpan)).coerceIn(1f, MAX_SCALE)
        val f = focus(e)
        val cx = width / 2f
        val cy = height / 2f

        val fux = cx + (initialFocusX - initialTx - cx) / initialScale
        val fuy = cy + (initialFocusY - initialTy - cy) / initialScale

        viewScale = newScale
        viewTx = f.x - cx - (fux - cx) * newScale
        viewTy = f.y - cy - (fuy - cy) * newScale
        clampPan()
        updateScreenRect()
        invalidate()
    }

    // ---------------------------------------------------------------- 笔画

    private fun startStroke(x: Float, y: Float) {
        // 新笔画开始 → 之前的待提交点立即落地
        commitPendingDot()
        drawing = true
        currentPoints.clear()
        currentPath.reset()
        addPoint(x, y)
    }

    private fun addPoint(x: Float, y: Float) {
        val p = toNorm(x, y)
        val last = currentPoints.lastOrNull()
        if (last != null) {
            val dx = p.x - last.x
            val dy = p.y - last.y
            if (dx * dx + dy * dy < 1e-7f) return
        }
        currentPoints.add(p)
        if (currentPoints.size == 1) currentPath.moveTo(nx(p.x), ny(p.y))
        else currentPath.lineTo(nx(p.x), ny(p.y))
        invalidate()
    }

    private fun finishStroke() {
        drawing = false
        if (currentPoints.isEmpty()) return
        val stroke = InkStroke(
            points = ArrayList(currentPoints),
            colorArgb = strokeColor,
            widthNorm = strokeWidthNorm,
            tool = tool,
        )
        currentPoints.clear()
        currentPath.reset()

        if (stroke.points.size == 1) {
            // 单点：延迟提交，给双击留出取消窗口
            pendingDot = stroke
            handler.removeCallbacks(pendingDotCommit)
            handler.postDelayed(pendingDotCommit, DOT_COMMIT_DELAY_MS)
        } else {
            onStrokeFinished?.invoke(stroke)
        }
        invalidate()
    }

    private fun commitPendingDot() {
        val dot = pendingDot ?: return
        pendingDot = null
        onStrokeFinished?.invoke(dot)
        invalidate()
    }

    private fun cancelPendingDot() {
        handler.removeCallbacks(pendingDotCommit)
        pendingDot = null
        invalidate()
    }

    private fun cancelStroke() {
        drawing = false
        currentPoints.clear()
        currentPath.reset()
        invalidate()
    }

    private fun eraseAt(sx: Float, sy: Float) {
        val p = toNorm(sx, sy)
        val r = (eraserDiameterPx / 2f) / screenRect.width().coerceAtLeast(1f)
        onEraseAt?.invoke(p, r)
    }

    // ---------------------------------------------------------------- 选择（贴图）

    private fun handleSelect(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downScreenX = event.x
                downScreenY = event.y
                val sel = selectedSticker()
                if (sel != null && hypot(event.x - handleCenter(sel).x, event.y - handleCenter(sel).y)
                    <= handleRadius() * 1.6f
                ) {
                    handlePressed = true
                    handler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                    invalidate()
                    return true
                }

                val p = toNorm(event.x, event.y)
                val idx = hitStickerNorm(p)
                if (idx >= 0) {
                    val changed = idx != selIndex
                    selIndex = idx
                    if (changed) {
                        updateDashAnimation()
                        onSelectionChanged?.invoke(ink.stickers[idx])
                    }
                    val s = ink.stickers[idx]
                    dragStartSticker = s
                    val c = stickerCenter(s)
                    dragDx = c.x - event.x
                    dragDy = c.y - event.y
                } else {
                    if (selIndex >= 0) {
                        selIndex = -1
                        updateDashAnimation()
                        onSelectionChanged?.invoke(null)
                    }
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (adjusting) {
                    updateAdjust(event.x, event.y)
                    return true
                }
                if (handlePressed) return true

                val s = selectedSticker() ?: return true
                val w = screenRect.width()
                val h = screenRect.height()
                if (w <= 0f || h <= 0f) return true
                val cx = ((event.x + dragDx - screenRect.left) / w).coerceIn(0f, 1f)
                val cy = ((event.y + dragDy - screenRect.top) / h).coerceIn(0f, 1f)
                if (abs(cx - s.cx) < 1e-5f && abs(cy - s.cy) < 1e-5f) return true
                ink.stickers[selIndex] = s.copy(cx = cx, cy = cy)
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                if (adjusting) {
                    commitAdjust()
                    adjusting = false
                }
                val start = dragStartSticker
                val now = selectedSticker()
                if (start != null && now != null && start != now) {
                    onStickerChanged?.invoke(start, now)
                }
                dragStartSticker = now
                handlePressed = false
                recordTapIfAny(event.x, event.y)
                invalidate()
                return true
            }
        }
        return true
    }

    private fun startAdjust() {
        if (!handlePressed) return
        val s = selectedSticker() ?: return
        adjusting = true
        adjustStart = s
        val c = stickerCenter(s)
        val h = handleCenter(s)
        adjustStartRotation = s.rotationDeg
        adjustStartW = s.wNorm
        adjustStartH = s.hNorm
        adjustStartAngle = atan2(h.y - c.y, h.x - c.x)
        adjustStartDist = hypot(h.x - c.x, h.y - c.y).coerceAtLeast(1f)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        invalidate()
    }

    /**
     * 调整中：
     * - 旋转按 [ROTATE_STEP_DEG] 吸附
     * - 缩放按「贴图对角线每变化 [SCALE_DIAGONAL_STEP_DP] dp 一档」量化
     */
    private fun updateAdjust(x: Float, y: Float) {
        val base = adjustStart ?: return
        if (selIndex !in ink.stickers.indices) return
        val c = stickerCenter(base)
        val ang = atan2(y - c.y, x - c.x)
        val dist = hypot(x - c.x, y - c.y)

        // ---- 旋转：5° 吸附 ----
        val rawRot = adjustStartRotation +
            Math.toDegrees((ang - adjustStartAngle).toDouble()).toFloat()
        val rot = round(rawRot / ROTATE_STEP_DEG) * ROTATE_STEP_DEG

        // ---- 缩放：按对角线长度量化 ----
        val d0 = hypot(
            adjustStartW * screenRect.width(),
            adjustStartH * screenRect.height(),
        ).coerceAtLeast(1f)
        val stepPx = SCALE_DIAGONAL_STEP_DP * density
        val targetDiag = d0 * (dist / adjustStartDist)
        val steps = round((targetDiag - d0) / stepPx)
        val quantizedDiag = (d0 + steps * stepPx).coerceAtLeast(stepPx)
        val ratio = quantizedDiag / d0

        val newW = (adjustStartW * ratio).coerceIn(0.05f, 1.5f)
        val newH = (adjustStartH * ratio).coerceIn(0.05f, 1.5f)
        val updated = base.copy(wNorm = newW, hNorm = newH, rotationDeg = rot)
        if (ink.stickers[selIndex] == updated) return
        ink.stickers[selIndex] = updated
        invalidate()
    }

    private fun commitAdjust() {
        val base = adjustStart ?: return
        val now = selectedSticker() ?: return
        adjustStart = now
        if (base != now) onStickerChanged?.invoke(base, now)
    }

    /** 外部：插入贴图后自动选中 */
    fun selectStickerByRef(sticker: Sticker) {
        val idx = ink.stickers.indexOf(sticker)
        if (idx >= 0) {
            selIndex = idx
            dragStartSticker = sticker
            updateDashAnimation()
            onSelectionChanged?.invoke(sticker)
            invalidate()
        }
    }
}