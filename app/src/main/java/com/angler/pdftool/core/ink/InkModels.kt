package com.angler.pdftool.core.ink

import java.io.File

/** 涂鸦工具 */
enum class InkTool(val label: String) {
    PEN("钢笔"),
    MARKER("记号笔"),
    HIGHLIGHTER("荧光笔"),
    ERASER("橡皮"),
    SELECT("选择"),
}

/**
 * 一笔涂鸦。坐标全部**归一化**（0..1，相对页面显示区域左上角），
 * 这样换设备尺寸/缩放都不影响。
 */
data class InkStroke(
    val points: List<NormPoint>,
    val colorArgb: Int,
    /** 线宽 / 页宽（归一化），导出时乘回页宽 */
    val widthNorm: Float,
    val tool: InkTool,
) {
    /** 记号笔 60% 不透明；荧光笔叠加 */
    val alpha: Float
        get() = when (tool) {
            InkTool.MARKER -> 0.6f
            InkTool.HIGHLIGHTER -> 0.35f
            else -> 1f
        }

    fun copyWithPoints(newPoints: List<NormPoint>) = copy(points = newPoints)
}

data class NormPoint(val x: Float, val y: Float)

/** 贴图：图片文件 + 归一化中心/尺寸 + 旋转角（度，顺时针） */
data class Sticker(
    val file: File,
    val cx: Float,
    val cy: Float,
    val wNorm: Float,
    val hNorm: Float,
    val rotationDeg: Float = 0f,
)

/** 单页的标注 */
data class PageInk(
    val strokes: MutableList<InkStroke> = mutableListOf(),
    val stickers: MutableList<Sticker> = mutableListOf(),
) {
    val isEmpty: Boolean get() = strokes.isEmpty() && stickers.isEmpty()
}

/**
 * 编辑状态 + 撤销栈。
 *
 * 撤销用命令模式（不是整页快照），100 步内存占用很小。
 */
class InkEditorState {

    private val pages = mutableMapOf<Int, PageInk>()
    private val undoStack = ArrayDeque<UndoAction>()
    private val redoStack = ArrayDeque<UndoAction>()

    companion object {
        const val MAX_UNDO = 100
    }

    private sealed interface UndoAction {
        val pageIndex: Int

        data class AddStroke(override val pageIndex: Int, val stroke: InkStroke) : UndoAction
        data class RemoveStroke(override val pageIndex: Int, val stroke: InkStroke, val at: Int) : UndoAction
        data class AddSticker(override val pageIndex: Int, val sticker: Sticker) : UndoAction
        data class RemoveSticker(override val pageIndex: Int, val sticker: Sticker, val at: Int) : UndoAction
        data class MoveSticker(
            override val pageIndex: Int,
            val sticker: Sticker,
            val oldCx: Float, val oldCy: Float, val oldW: Float, val oldH: Float,
        ) : UndoAction

        /** 橡皮一次拖拽 = 一条撤销：整页笔画列表的前后快照 */
        data class ReplaceStrokes(
            override val pageIndex: Int,
            val before: List<InkStroke>,
            val after: List<InkStroke>,
        ) : UndoAction
    }

    fun page(index: Int): PageInk = pages.getOrPut(index) { PageInk() }

    fun hasEdits(): Boolean = pages.values.any { !it.isEmpty }

    fun editedPages(): List<Int> = pages.filterValues { !it.isEmpty }.keys.sorted()

    fun totalStrokes(): Int = pages.values.sumOf { it.strokes.size }

    // ---------------------------------------------------------------- 笔画

    fun addStroke(pageIndex: Int, stroke: InkStroke) {
        page(pageIndex).strokes.add(stroke)
        push(UndoAction.AddStroke(pageIndex, stroke))
    }

    // ------------------------------------------------- 橡皮：按位置+粗细局部擦除

    private var erasePage = -1
    private var eraseBefore: List<InkStroke>? = null

    /** 一次橡皮拖拽开始：快照整页笔画，结束时合并成一条撤销记录 */
    fun beginErase(pageIndex: Int) {
        erasePage = pageIndex
        eraseBefore = page(pageIndex).strokes.toList()
    }

    /**
     * 在 (x,y) 处用半径 radiusNorm 的橡皮擦除。
     * 被擦到的笔画会按「未擦中的连续点段」切分成多笔，而不是整笔删除。
     *
     * @return 是否真的改动了内容
     */
    fun eraseAtPartial(pageIndex: Int, x: Float, y: Float, radiusNorm: Float): Boolean {
        val p = page(pageIndex)
        var changed = false
        val out = ArrayList<InkStroke>(p.strokes.size + 4)
        for (s in p.strokes) {
            val pieces = splitByEraser(s, x, y, radiusNorm)
            if (pieces == null) {
                out.add(s)                  // 没擦中，原样保留
            } else {
                out.addAll(pieces)          // 擦中：用切分后的若干段替换
                changed = true
            }
        }
        if (changed) {
            p.strokes.clear()
            p.strokes.addAll(out)
        }
        return changed
    }

    /**
     * 把一笔按橡皮圆切开。
     * @return null 表示完全没擦中；空列表表示整笔被擦光；否则是切分后的各段
     */
    private fun splitByEraser(
        s: InkStroke,
        ex: Float, ey: Float, r: Float,
    ): List<InkStroke>? {
        // 橡皮半径 + 半个线宽，保证细笔画也能被擦到
        val hitR = r + s.widthNorm / 2f
        val hitSq = hitR * hitR
        var touched = false
        val runs = ArrayList<MutableList<NormPoint>>(2)
        var cur = ArrayList<NormPoint>()

        for (pt in s.points) {
            val dx = pt.x - ex
            val dy = pt.y - ey
            if (dx * dx + dy * dy <= hitSq) {
                touched = true
                if (cur.size >= 2) runs.add(cur)
                cur = ArrayList()
            } else {
                cur.add(pt)
            }
        }
        if (cur.size >= 2) runs.add(cur)

        if (!touched) return null
        return runs.map { s.copy(points = it) }
    }

    /** 一次橡皮拖拽结束：有变化就压入一条撤销记录 */
    fun endErase(pageIndex: Int): Boolean {
        val before = eraseBefore ?: return false
        eraseBefore = null
        val page = erasePage
        erasePage = -1
        if (page != pageIndex) return false
        val after = page(pageIndex).strokes.toList()
        if (before == after) return false
        push(UndoAction.ReplaceStrokes(pageIndex, before, after))
        return true
    }

    // ---------------------------------------------------------------- 贴图

    fun addSticker(pageIndex: Int, sticker: Sticker) {
        page(pageIndex).stickers.add(sticker)
        push(UndoAction.AddSticker(pageIndex, sticker))
    }

    fun removeSticker(pageIndex: Int, sticker: Sticker): Boolean {
        val p = page(pageIndex)
        val idx = p.stickers.indexOf(sticker)
        if (idx < 0) return false
        p.stickers.removeAt(idx)
        push(UndoAction.RemoveSticker(pageIndex, sticker, idx))
        return true
    }

    /** 移动/缩放后替换（用于撤销时还原） */
    fun updateSticker(pageIndex: Int, old: Sticker, new: Sticker) {
        val p = page(pageIndex)
        val idx = p.stickers.indexOf(old)
        if (idx < 0) return
        p.stickers[idx] = new
        push(UndoAction.MoveSticker(pageIndex, old, old.cx, old.cy, old.wNorm, old.hNorm))
    }

    /** 贴图命中测试（从后往前，后画的在上层），返回最上层命中的 */
    fun hitSticker(pageIndex: Int, x: Float, y: Float): Sticker? {
        val p = page(pageIndex)
        for (i in p.stickers.indices.reversed()) {
            val s = p.stickers[i]
            if (x >= s.cx - s.wNorm / 2 && x <= s.cx + s.wNorm / 2 &&
                y >= s.cy - s.hNorm / 2 && y <= s.cy + s.hNorm / 2
            ) return s
        }
        return null
    }

    // ---------------------------------------------------------------- 撤销 / 重做

    private fun push(action: UndoAction) {
        undoStack.addLast(action)
        while (undoStack.size > MAX_UNDO) undoStack.removeFirst()
        redoStack.clear()   // 新操作让重做失效
    }

    fun canUndo(): Boolean = undoStack.isNotEmpty()
    fun canRedo(): Boolean = redoStack.isNotEmpty()

    fun undo(): Int? {
        val a = undoStack.removeLastOrNull() ?: return null
        apply(a, inverse = true)
        redoStack.addLast(a)
        return a.pageIndex
    }

    fun redo(): Int? {
        val a = redoStack.removeLastOrNull() ?: return null
        apply(a, inverse = false)
        undoStack.addLast(a)
        return a.pageIndex
    }

    private fun apply(a: UndoAction, inverse: Boolean) {
        val p = page(a.pageIndex)
        when (a) {
            is UndoAction.AddStroke ->
                if (inverse) p.strokes.remove(a.stroke) else p.strokes.add(a.stroke)

            is UndoAction.RemoveStroke ->
                if (inverse) p.strokes.add(a.at.coerceAtMost(p.strokes.size), a.stroke)
                else p.strokes.remove(a.stroke)

            is UndoAction.AddSticker ->
                if (inverse) p.stickers.remove(a.sticker) else p.stickers.add(a.sticker)

            is UndoAction.RemoveSticker ->
                if (inverse) p.stickers.add(a.at.coerceAtMost(p.stickers.size), a.sticker)
                else p.stickers.remove(a.sticker)

            is UndoAction.ReplaceStrokes -> {
                p.strokes.clear()
                p.strokes.addAll(if (inverse) a.before else a.after)
            }

            is UndoAction.MoveSticker -> {
                val idx = p.stickers.indexOf(a.sticker)
                if (idx >= 0) {
                    if (inverse) {
                        p.stickers[idx] = a.sticker.copy(cx = a.oldCx, cy = a.oldCy, wNorm = a.oldW, hNorm = a.oldH)
                    } else {
                        p.stickers[idx] = a.sticker
                    }
                }
            }
        }
    }
}