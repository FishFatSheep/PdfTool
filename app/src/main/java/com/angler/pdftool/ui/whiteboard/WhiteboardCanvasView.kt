package com.angler.pdftool.ui.whiteboard

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import com.angler.pdftool.core.image.ImageDecoder
import com.angler.pdftool.core.whiteboard.ImageItem
import com.angler.pdftool.core.whiteboard.TextBox
import com.angler.pdftool.core.whiteboard.WbPage
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin

/**
 * 白板画布：白纸 + 图片 + 选中态 + 二指缩放平移。
 *
 * ## 手势
 * - **双指**：缩放（1×–6×）+ 平移，焦点锚定；中途松一根手指立即结束变换
 * - **双击**：复位缩放
 * - **单指**：点选 / 拖动元素 / 拖手柄
 * - **长按图片手柄 260ms**：进入「调整」——拖动同时旋转（5° 吸附）与缩放（6dp 一档）
 *
 * ## 数据流
 * 画布不持有文档真相，任何编辑都通过 [onPageEdited] 回写 Activity，
 * 否则会出现「边框跟着手指动、文字却不动」的问题。
 */
class WhiteboardCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var page: WbPage? = null

    // ---------- 铺满屏幕的基础变换 ----------
    private var fitScale = 1f
    private var fitOffsetX = 0f
    private var fitOffsetY = 0f

    // ---------- 用户缩放平移 ----------
    private var zoom = 1f
    private var viewTx = 0f
    private var viewTy = 0f

    private val density = resources.displayMetrics.density
    private val pageRect = RectF()

    var selectedImageId: String? = null
        private set
    var selectedTextId: String? = null
        private set

    /** 画布编辑结果回写（Activity 负责写文档 + 重排文字框） */
    var onPageEdited: ((WbPage) -> Unit)? = null
    var onSelectionChanged: ((imageId: String?, textId: String?) -> Unit)? = null
    /** 缩放/平移变化（Activity 需要重排文字框） */
    var onViewportChanged: (() -> Unit)? = null
    var onBlankTap: ((xPt: Float, yPt: Float) -> Unit)? = null
    /** 长按已选中的文字框 → 进入文字编辑 */
    var onTextLongPress: ((id: String) -> Unit)? = null


    var showBoxHints: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    // ---------- 画笔 ----------
    private val pagePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55000000
        style = Paint.Style.FILL
    }
    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val borderBlack = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = 0xFF000000.toInt()
    }
    private val borderWhite = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = 0xFFFFFFFF.toInt()
    }
    private val boxBorderBlue = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        color = 0xFF2196F3.toInt()
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 4f * density), 0f)
    }
    private val boxBorderWhitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        color = 0xCCFFFFFF.toInt()
    }
    private val boxBorderHint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0x662196F3
        pathEffect = DashPathEffect(floatArrayOf(4f * density, 5f * density), 0f)
    }
    private val boxHintFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x0A2196F3
    }
    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF2196F3.toInt()
    }
    private val handleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = 0xFFFFFFFF.toInt()
    }
    private val handleIcon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = 0xFFFFFFFF.toInt()
    }
    private val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xCC000000.toInt()
    }
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12f * density
        isFakeBoldText = true
    }

    private val imageCache = HashMap<String, Bitmap?>()

    /** 原 PDF 页背景（模式 B）；null = 纯白页 */
    private var pageBitmap: Bitmap? = null
    private val pageBitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    // ---------- 手势状态 ----------
    private var draggingImage: ImageItem? = null
    private var draggingText: TextBox? = null
    private var resizingText = false

    // ---------- 点击 / 拖动判定（避免"点一下就移位"） ----------
    private var downX = 0f
    private var downY = 0f
    /** 位移超过阈值后才算拖动 */
    private var dragStarted = false
    /** 按下时命中的所有图层（从上到下）；抬起没拖动 = 一次点击 → 轮换选择 */
    private var downHits: List<Hit> = emptyList()
    private var pendingBlank = false
    private val grabOffsetPt = PointF()

    private var lastTapTargetId: String? = null

    // ---------- 长按文字框进入编辑 ----------
    private var longPressedText: TextBox? = null
    private var textLongPressFired = false
    private val TEXT_LONG_PRESS_MS = 450L
    private val textLongPressRunnable = Runnable {
        val box = longPressedText
        if (box != null && !dragStarted) {
            textLongPressFired = true
            onTextLongPress?.invoke(box.id)
        }
    }

    /** 触摸冗余（dp）：手指点击不精确，命中判定要放宽 */
    private val hitTolerancePx: Float get() = 8 * density
    private val touchSlopPx: Float get() = 8 * density


    private var handlePressed = false
    private var adjusting = false
    private var adjustStart: ImageItem? = null
    private var adjustStartRotation = 0f
    private var adjustStartW = 0f
    private var adjustStartH = 0f
    private var adjustStartAngle = 0f
    private var adjustStartDist = 1f

    private var transforming = false
    private var initialSpan = 0f
    private var initialZoom = 1f
    private var initialFocusX = 0f
    private var initialFocusY = 0f
    private var initialTx = 0f
    private var initialTy = 0f

    private var lastTapAt = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    private var dashPhase = 0f
    private var dashAnimator: ValueAnimator? = null

    private val longPressRunnable = Runnable { startAdjust() }

    companion object {
        private const val PADDING_DP = 12f
        private const val HANDLE_DP = 14f
        private const val MAX_ZOOM = 6f
        private const val LONG_PRESS_MS = 260L
        private const val ROTATE_STEP_DEG = 5f
        private const val SCALE_STEP_DP = 6f
        private const val DOUBLE_TAP_MS = 300L
        private const val DASH_LEN_DP = 5f
    }

    // ================================================================ 数据

    /** 设置当前页背景（模式 B 的原 PDF 页）；传 null 表示白底 */
    fun setPageBackground(bmp: Bitmap?) {
        pageBitmap = bmp
        invalidate()
    }

    fun setPage(p: WbPage?) {
        page = p
        if (p == null) {
            selectedTextId = null
            selectedImageId = null
            stopDashAnimation()
        }
        updateFitTransform()
        invalidate()
        onViewportChanged?.invoke()
    }

    /** Activity → 画布（不回调 onPageEdited） */
    fun updatePageInPlace(p: WbPage) {
        page = p
        invalidate()
    }

    fun currentPage(): WbPage? = page

    fun clearSelection() {
        selectedTextId = null
        selectedImageId = null
        stopDashAnimation()
        onSelectionChanged?.invoke(null, null)
        invalidate()
    }

    fun selectText(id: String?) {
        selectedTextId = id
        if (id != null) {
            selectedImageId = null
            stopDashAnimation()
        }
        onSelectionChanged?.invoke(selectedImageId, selectedTextId)
        invalidate()
    }

    fun selectImage(item: ImageItem) {
        selectedImageId = item.id
        selectedTextId = null
        startDashAnimation()
        onSelectionChanged?.invoke(item.id, null)
        invalidate()
    }

    fun clearImageCache() = imageCache.clear()

    /** 把编辑结果写回自身并通知 Activity（唯一正确的写入口） */
    private fun emitPage(updated: WbPage) {
        page = updated
        invalidate()
        onPageEdited?.invoke(updated)
    }

    // ================================================================ 视口

    /** 有效缩放：pt → px */
    fun viewScale(): Float = fitScale * zoom

    fun currentZoom(): Float = zoom

    fun ptToViewX(xPt: Float): Float {
        val cx = width / 2f
        return cx + (fitOffsetX + xPt * fitScale - cx) * zoom + viewTx
    }

    fun ptToViewY(yPt: Float): Float {
        val cy = height / 2f
        return cy + (fitOffsetY + yPt * fitScale - cy) * zoom + viewTy
    }

    fun viewToPtX(x: Float): Float {
        val cx = width / 2f
        return ((x - viewTx - cx) / zoom + cx - fitOffsetX) / fitScale
    }

    fun viewToPtY(y: Float): Float {
        val cy = height / 2f
        return ((y - viewTy - cy) / zoom + cy - fitOffsetY) / fitScale
    }

    fun resetZoom() {
        if (zoom == 1f && viewTx == 0f && viewTy == 0f) return
        zoom = 1f
        viewTx = 0f
        viewTy = 0f
        onViewportChanged?.invoke()
        invalidate()
    }

    private fun updateFitTransform() {
        val p = page ?: return
        if (width == 0 || height == 0) return
        val pad = PADDING_DP * density
        val availW = width - pad * 2
        val availH = height - pad * 2
        fitScale = min(availW / p.widthPt, availH / p.heightPt)
        fitOffsetX = (width - p.widthPt * fitScale) / 2f
        fitOffsetY = (height - p.heightPt * fitScale) / 2f
    }

    /** 页面至少 25% 留在屏幕内（与涂鸦一致） */
    private fun clampPan() {
        if (zoom <= 1.0001f) {
            zoom = 1f
            viewTx = 0f
            viewTy = 0f
            return
        }
        val p = page ?: return
        val l = ptToViewX(0f)
        val t = ptToViewY(0f)
        val r = ptToViewX(p.widthPt)
        val b = ptToViewY(p.heightPt)
        val minVisible = 0.25f * min(width.toFloat(), height.toFloat())
        var dx = 0f
        var dy = 0f
        if (r < minVisible) dx = minVisible - r
        if (l > width - minVisible) dx = (width - minVisible) - l
        if (b < minVisible) dy = minVisible - b
        if (t > height - minVisible) dy = (height - minVisible) - t
        viewTx += dx
        viewTy += dy
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateFitTransform()
        onViewportChanged?.invoke()
    }

    // ================================================================ 绘制

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = page ?: return
        if (width == 0) return

        val l = ptToViewX(0f)
        val t = ptToViewY(0f)
        val r = ptToViewX(p.widthPt)
        val b = ptToViewY(p.heightPt)
        pageRect.set(l, t, r, b)
        if (pageRect.isEmpty) return

        canvas.drawRect(
            pageRect.left + 3f * density, pageRect.top + 3f * density,
            pageRect.right + 3f * density, pageRect.bottom + 3f * density,
            shadowPaint,
        )
        canvas.drawRect(pageRect, pagePaint)

        // 模式 B：原 PDF 页作为背景铺满页面
        pageBitmap?.let { bmp ->
            if (!bmp.isRecycled) canvas.drawBitmap(bmp, null, pageRect, pageBitmapPaint)
        }

        for (img in p.images) drawImage(canvas, img, img.id == selectedImageId)

        if (showBoxHints) {
            for (box in p.texts) {
                if (box.id != selectedTextId) drawBoxHint(canvas, box)
            }
        }
        selectedTextId?.let { id ->
            p.texts.firstOrNull { it.id == id }?.let { drawTextSelection(canvas, it) }
        }

        drawZoomBadge(canvas)
    }

    private fun drawZoomBadge(canvas: Canvas) {
        if (zoom <= 1.01f) return
        val label = "${(zoom * 100).toInt()}%"
        val tw = badgeText.measureText(label)
        val padH = 8f * density
        val padV = 4f * density
        val rh = badgeText.textSize + padV * 2
        val left = width - tw - padH * 2 - 12f * density
        val top = 12f * density
        canvas.drawRoundRect(
            left, top, left + tw + padH * 2, top + rh,
            6f * density, 6f * density, badgeBg,
        )
        canvas.drawText(label, left + padH, top + rh - padV - 2f * density, badgeText)
    }

    // ---------------------------------------------------------------- 图片

    private fun imageRect(img: ImageItem): RectF {
        val p = page ?: return RectF()
        val w = img.wNorm * p.widthPt * viewScale()
        val h = img.hNorm * p.heightPt * viewScale()
        val cx = ptToViewX(img.cx * p.widthPt)
        val cy = ptToViewY(img.cy * p.heightPt)
        return RectF(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
    }

    private fun imageCenter(img: ImageItem): PointF {
        val p = page ?: return PointF()
        return PointF(
            ptToViewX(img.cx * p.widthPt),
            ptToViewY(img.cy * p.heightPt),
        )
    }

    /** 手柄在「未旋转坐标系」的右上角，再按旋转角换算到屏幕 */
    private fun handleCenter(img: ImageItem): PointF {
        val r = imageRect(img)
        val c = imageCenter(img)
        val hw = r.width() / 2f
        val hh = r.height() / 2f
        val rad = Math.toRadians(img.rotationDeg.toDouble())
        val lx = hw
        val ly = -hh
        return PointF(
            c.x + (lx * cos(rad) - ly * sin(rad)).toFloat(),
            c.y + (lx * sin(rad) + ly * cos(rad)).toFloat(),
        )
    }

    private fun handleRadius() = HANDLE_DP * density

    private fun drawImage(canvas: Canvas, img: ImageItem, selected: Boolean) {
        val bmp = imageCache.getOrPut(img.source.absolutePath) {
            runCatching {
                ImageDecoder.decode(img.source, maxEdgePx = 1536, applyExif = true).bitmap
            }.getOrNull()
        } ?: return

        val rect = imageRect(img)
        val c = imageCenter(img)
        canvas.save()
        canvas.rotate(img.rotationDeg, c.x, c.y)
        canvas.drawBitmap(bmp, null, rect, imagePaint)
        if (selected) {
            canvas.drawRect(rect, borderBlack)
            borderWhite.pathEffect = DashPathEffect(
                floatArrayOf(DASH_LEN_DP * density, DASH_LEN_DP * density), dashPhase,
            )
            canvas.drawRect(rect, borderWhite)
        }
        canvas.restore()
        if (selected) drawHandle(canvas, handleCenter(img))
    }

    private fun drawHandle(canvas: Canvas, h: PointF) {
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

    // ---------------------------------------------------------------- 文字框

    private fun textRect(box: TextBox): RectF = textRect(box, 0f)

    /** tol：命中冗余（px），只用于点击命中，绘制时传 0 */
    private fun textRect(box: TextBox, tol: Float): RectF = RectF(
        ptToViewX(box.xPt) - tol, ptToViewY(box.yPt) - tol,
        ptToViewX(box.xPt + box.wPt) + tol, ptToViewY(box.yPt + box.hPt) + tol,
    )

    private fun textHandleCenter(box: TextBox): PointF {
        val r = textRect(box)
        return PointF(r.right, r.bottom)
    }

    private fun drawTextSelection(canvas: Canvas, box: TextBox) {
        val r = textRect(box)
        canvas.drawRect(r, boxBorderWhitePaint)
        canvas.drawRect(r, boxBorderBlue)
        drawHandle(canvas, textHandleCenter(box))
    }

    private fun drawBoxHint(canvas: Canvas, box: TextBox) {
        val r = textRect(box)
        canvas.drawRect(r, boxHintFill)
        canvas.drawRect(r, boxBorderHint)
    }

    // ================================================================ 命中

    /** 命中的图层（按 id 比较即可） */
    private sealed class Hit(val id: String) {
        class T(val box: TextBox) : Hit(box.id)
        class I(val img: ImageItem) : Hit(img.id)
    }

    /**
     * 命中所有重叠图层，**按从上到下的顺序**返回。
     *
     * 图层顺序与导出绘制顺序一致：先画图片、后画文字 → 文字在上；
     * 同类内部后添加的在上。
     */
    private fun hitStack(x: Float, y: Float): List<Hit> {
        val p = page ?: return emptyList()
        val tol = hitTolerancePx
        val out = ArrayList<Hit>()
        for (i in p.texts.indices.reversed()) {
            if (textRect(p.texts[i], tol).contains(x, y)) out.add(Hit.T(p.texts[i]))
        }
        for (i in p.images.indices.reversed()) {
            if (hitsImage(p.images[i], x, y, tol)) out.add(Hit.I(p.images[i]))
        }
        return out
    }

    private fun hitsImage(img: ImageItem, x: Float, y: Float, tol: Float): Boolean {
        val r = imageRect(img)
        val c = imageCenter(img)
        val rad = Math.toRadians(-img.rotationDeg.toDouble())
        val dx = x - c.x
        val dy = y - c.y
        val lx = (dx * cos(rad) - dy * sin(rad)).toFloat()
        val ly = (dx * sin(rad) + dy * cos(rad)).toFloat()
        return abs(lx) <= r.width() / 2 + tol && abs(ly) <= r.height() / 2 + tol
    }

    private fun near(x: Float, y: Float, p: PointF): Boolean =
        hypot(x - p.x, y - p.y) <= handleRadius() * 1.6f

    private fun selectedImage(): ImageItem? =
        selectedImageId?.let { id -> page?.images?.firstOrNull { it.id == id } }

    private fun selectedText(): TextBox? =
        selectedTextId?.let { id -> page?.texts?.firstOrNull { it.id == id } }

    // ================================================================ 触摸

    fun handleTouch(event: MotionEvent): Boolean {
        val p = page ?: return false
        val lastIndex = event.pointerCount - 1

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                dragStarted = false
                pendingBlank = false
                downHits = emptyList()

                // 先判定双击（isDoubleTap 内部会记录本次点击）
                val isDouble = isDoubleTap(event.x, event.y, event.eventTime)
                if (zoom > 1.01f && isDouble) {
                    resetZoom()
                    return true
                }
                // 1) 图片手柄（可长按进入调整）
                selectedImage()?.let { img ->
                    if (near(event.x, event.y, handleCenter(img))) {
                        handlePressed = true
                        postDelayed(longPressRunnable, LONG_PRESS_MS)
                        invalidate()
                        return true
                    }
                }
                // 2) 文字框手柄（缩放）
                selectedText()?.let { box ->
                    if (near(event.x, event.y, textHandleCenter(box))) {
                        resizingText = true
                        draggingText = box
                        invalidate()
                        return true
                    }
                }

                val hits = hitStack(event.x, event.y)
                if (hits.isEmpty()) {
                    pendingBlank = true
                    return true
                }

                // 注意：这里不做「双击进入编辑」。
                // 双击会让快速连点（切换重叠图层）被吞掉，导致轮换失效；
                // 编辑入口改为底部面板的「编辑」按钮。

                // 按住「已选中的文字框」450ms → 进入文字编辑
                val topText = hits.firstOrNull { it is Hit.T } as? Hit.T
                if (topText != null && selectedTextId == topText.id) {
                    longPressedText = topText.box
                    textLongPressFired = false
                    postDelayed(textLongPressRunnable, TEXT_LONG_PRESS_MS)
                }

                // 按下只记录命中，不改选择；真正动作在 MOVE（拖动）或 UP（点击轮换）
                downHits = hits
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                downHits = emptyList()
                pendingBlank = false
                if (event.pointerCount >= 2) {
                    beginTransform(event)
                    return true
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (transforming) {
                    updateTransform(event)
                    return true
                }
                if (adjusting) {
                    updateAdjust(event.x, event.y)
                    return true
                }
                if (handlePressed) return true
                if (resizingText) {
                    resizeSelectedText(event)
                    return true
                }

                // 关键：超过触摸阈值才算拖动；否则当点击，抬手时才轮换图层
                if (downHits.isNotEmpty() && !dragStarted) {
                    if (hypot(event.x - downX, event.y - downY) <= touchSlopPx) return true
                    removeCallbacks(textLongPressRunnable)
                    longPressedText = null

                    // 拖当前选中且手指下的对象；没有就拖最上层
                    val curId = selectedTextId ?: selectedImageId
                    val pick = downHits.firstOrNull { it.id == curId } ?: downHits.first()
                    when (pick) {
                        is Hit.T -> {
                            if (selectedTextId != pick.id) selectText(pick.id)
                            draggingText = pick.box
                            grabOffsetPt.set(
                                viewToPtX(downX) - pick.box.xPt,
                                viewToPtY(downY) - pick.box.yPt,
                            )
                        }
                        is Hit.I -> {
                            if (selectedImageId != pick.id) selectImage(pick.img)
                            draggingImage = pick.img
                            grabOffsetPt.set(
                                viewToPtX(downX) / p.widthPt - pick.img.cx,
                                viewToPtY(downY) / p.heightPt - pick.img.cy,
                            )
                        }
                    }
                    dragStarted = true
                }
                if (draggingImage != null) {
                    moveSelectedImage(event)
                    return true
                }
                if (draggingText != null) {
                    moveSelectedText(event)
                    return true
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // 关键：中途松一根手指必须结束变换，否则 span 归零会把缩放钳回 1×
                if (transforming) {
                    endTransform()
                    return true
                }
                if (lastIndex >= 0) return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                if (adjusting) {
                    adjusting = false
                    adjustStart = null
                }
                if (transforming) endTransform()

                removeCallbacks(textLongPressRunnable)
                longPressedText = null

                val isTap = event.actionMasked == MotionEvent.ACTION_UP
                when {
                    // 长按已经进入编辑，这一下不算点击（也不轮换图层）
                    textLongPressFired -> {
                        textLongPressFired = false
                        lastTapTargetId = null
                        lastTapAt = 0
                    }
                    isTap && pendingBlank -> {
                        clearSelection()
                        onBlankTap?.invoke(viewToPtX(event.x), viewToPtY(event.y))
                        lastTapTargetId = null
                    }
                    // 点击（没拖动）→ 在重叠图层之间轮换选择
                    isTap && downHits.isNotEmpty() && !dragStarted -> {
                        val curId = selectedTextId ?: selectedImageId
                        val idx = downHits.indexOfFirst { it.id == curId }
                        val target =
                            if (idx >= 0) downHits[(idx + 1) % downHits.size] else downHits.first()
                        when (target) {
                            is Hit.T -> selectText(target.id)
                            is Hit.I -> selectImage(target.img)
                        }
                        lastTapTargetId = target.id
                    }
                    else -> {
                        // 拖动结束：不能把松手当成双击的第一下
                        lastTapTargetId = null
                        lastTapAt = 0
                    }
                }

                pendingBlank = false
                downHits = emptyList()
                dragStarted = false
                draggingImage = null
                draggingText = null
                resizingText = false
                handlePressed = false
                invalidate()
                return true
            }
        }
        return false
    }
    // ---------------------------------------------------------------- 元素拖动

    private fun moveSelectedImage(event: MotionEvent) {
        val p = page ?: return
        val start = draggingImage ?: return
        val cur = p.images.firstOrNull { it.id == start.id } ?: return
        // 用抓取偏移，避免按下瞬间元素跳到手指中心
        val ncx = (viewToPtX(event.x) / p.widthPt - grabOffsetPt.x).coerceIn(0f, 1f)
        val ncy = (viewToPtY(event.y) / p.heightPt - grabOffsetPt.y).coerceIn(0f, 1f)
        val updated = cur.copy(cx = ncx, cy = ncy)
        draggingImage = updated
        emitPage(p.copy(images = p.images.map { if (it.id == updated.id) updated else it }))
    }

    private fun moveSelectedText(event: MotionEvent) {
        val p = page ?: return
        val start = draggingText ?: return
        val cur = p.texts.firstOrNull { it.id == start.id } ?: return
        // 用抓取偏移，避免按下瞬间元素跳到手指中心
        val nx = viewToPtX(event.x) - grabOffsetPt.x
        val ny = viewToPtY(event.y) - grabOffsetPt.y
        val updated = cur.copy(
            xPt = nx.coerceIn(0f, (p.widthPt - cur.wPt).coerceAtLeast(0f)),
            yPt = ny.coerceIn(0f, (p.heightPt - cur.hPt).coerceAtLeast(0f)),
        )
        draggingText = updated
        emitPage(p.copy(texts = p.texts.map { if (it.id == updated.id) updated else it }))
    }

    private fun resizeSelectedText(event: MotionEvent) {
        val p = page ?: return
        val cur = selectedText() ?: return
        val relX = viewToPtX(event.x) - cur.xPt
        val relY = viewToPtY(event.y) - cur.yPt
        val updated = cur.copy(
            wPt = relX.coerceIn(40f, p.widthPt - cur.xPt),
            hPt = relY.coerceIn(20f, p.heightPt - cur.yPt),
        )
        draggingText = updated
        emitPage(p.copy(texts = p.texts.map { if (it.id == updated.id) updated else it }))
    }

    // ---------------------------------------------------------------- 长按调整（旋转 + 缩放）

    private fun startAdjust() {
        if (!handlePressed) return
        val img = selectedImage() ?: return
        adjusting = true
        adjustStart = img
        adjustStartRotation = img.rotationDeg
        adjustStartW = img.wNorm
        adjustStartH = img.hNorm
        val c = imageCenter(img)
        val h = handleCenter(img)
        adjustStartAngle = atan2(h.y - c.y, h.x - c.x)
        adjustStartDist = hypot(h.x - c.x, h.y - c.y).coerceAtLeast(1f)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        invalidate()
    }

    private fun updateAdjust(x: Float, y: Float) {
        val p = page ?: return
        val base = adjustStart ?: return
        val c = imageCenter(base)
        val ang = atan2(y - c.y, x - c.x)
        val dist = hypot(x - c.x, y - c.y)

        // 旋转：5° 吸附
        val rawRot = adjustStartRotation +
            Math.toDegrees((ang - adjustStartAngle).toDouble()).toFloat()
        val rot = round(rawRot / ROTATE_STEP_DEG) * ROTATE_STEP_DEG

        // 缩放：按对角线长度量化（6dp 一档）
        val w0 = adjustStartW * p.widthPt * viewScale()
        val h0 = adjustStartH * p.heightPt * viewScale()
        val d0 = hypot(w0, h0).coerceAtLeast(1f)
        val stepPx = SCALE_STEP_DP * density
        val targetDiag = d0 * (dist / adjustStartDist)
        val steps = round((targetDiag - d0) / stepPx)
        val quantized = (d0 + steps * stepPx).coerceAtLeast(stepPx)
        val ratio = quantized / d0

        val nw = (adjustStartW * ratio).coerceIn(0.02f, 1.2f)
        val nh = (adjustStartH * ratio).coerceIn(0.02f, 1.2f)
        val updated = base.copy(wNorm = nw, hNorm = nh, rotationDeg = rot)
        if (p.images.firstOrNull { it.id == base.id } == updated) return
        emitPage(p.copy(images = p.images.map { if (it.id == updated.id) updated else it }))
    }

    // ---------------------------------------------------------------- 视口变换

    private fun beginTransform(e: MotionEvent) {
        if (e.pointerCount < 2) return
        removeCallbacks(longPressRunnable)
        draggingImage = null
        draggingText = null
        resizingText = false
        handlePressed = false
        adjusting = false
        adjustStart = null

        transforming = true
        initialSpan = span(e)
        initialZoom = zoom
        val f = focus(e)
        initialFocusX = f.x
        initialFocusY = f.y
        initialTx = viewTx
        initialTy = viewTy
    }

    private fun updateTransform(e: MotionEvent) {
        // 防御：只剩一根手指时绝不能继续算缩放
        if (e.pointerCount < 2) return
        if (initialSpan < 1f) return
        val sp = span(e)
        if (sp < 1f) return

        val newZoom = (initialZoom * (sp / initialSpan)).coerceIn(1f, MAX_ZOOM)
        val f = focus(e)
        val cx = width / 2f
        val cy = height / 2f

        // 焦点锚定：捏合中心下的内容保持不动
        val fux = cx + (initialFocusX - initialTx - cx) / initialZoom
        val fuy = cy + (initialFocusY - initialTy - cy) / initialZoom

        zoom = newZoom
        viewTx = f.x - cx - (fux - cx) * newZoom
        viewTy = f.y - cy - (fuy - cy) * newZoom
        clampPan()
        onViewportChanged?.invoke()
        invalidate()
    }

    private fun endTransform() {
        transforming = false
        initialSpan = 0f
        if (zoom <= 1.0001f) {
            zoom = 1f
            viewTx = 0f
            viewTy = 0f
        }
        onViewportChanged?.invoke()
        invalidate()
    }

    private fun span(e: MotionEvent): Float {
        if (e.pointerCount < 2) return 0f
        val dx = e.getX(0) - e.getX(1)
        val dy = e.getY(0) - e.getY(1)
        return hypot(dx, dy)
    }

    private fun focus(e: MotionEvent): PointF {
        if (e.pointerCount < 2) return PointF(e.x, e.y)
        var sx = 0f
        var sy = 0f
        for (i in 0 until e.pointerCount) {
            sx += e.getX(i)
            sy += e.getY(i)
        }
        return PointF(sx / e.pointerCount, sy / e.pointerCount)
    }

    /** 用事件时间戳判断双击（比 SystemClock 更准，也方便测试注入） */
    private fun isDoubleTap(x: Float, y: Float, eventTime: Long): Boolean {
        val now = eventTime
        val dt = now - lastTapAt
        val d = hypot(x - lastTapX, y - lastTapY)
        lastTapAt = now
        lastTapX = x
        lastTapY = y
        return dt < DOUBLE_TAP_MS && d < 80f * density
    }

    // ---------------------------------------------------------------- 虚线动画

    private fun startDashAnimation() {
        if (dashAnimator != null) return
        dashAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 700
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                dashPhase = (it.animatedValue as Float) * 10f * density
                invalidate()
            }
            start()
        }
    }

    private fun stopDashAnimation() {
        dashAnimator?.cancel()
        dashAnimator = null
        dashPhase = 0f
    }

    override fun onDetachedFromWindow() {
        stopDashAnimation()
        super.onDetachedFromWindow()
    }
}
