package com.angler.pdftool.core.whiteboard

import com.angler.pdftool.core.font.FontProvider
import java.util.UUID

/** 页面来源 */
enum class PageKind {
    /** 白板新建页（可编辑） */
    BLANK,

    /** 原 PDF 页（只读，模式 B 用） */
    ORIGINAL,
}

enum class TextAlign(val label: String) {
    LEFT("左"),
    CENTER("中"),
    RIGHT("右"),
}

/** 一段文字的样式（富文本的最小单位） */
data class RunStyle(
    val family: FontProvider.Family = FontProvider.Family.SANS,
    val weight: Int = 400,
    val sizePt: Float = 14f,
    val colorArgb: Int = 0xFF000000.toInt(),
)

/** 样式区间：[start, end) 使用该样式，必须能完整覆盖文字 */
data class StyleRun(val start: Int, val end: Int, val style: RunStyle)

/** 段落样式（排版：对齐 / 行距 / 首行缩进 / 段前段后） */
data class ParaStyle(
    val align: TextAlign = TextAlign.LEFT,
    val lineSpacing: Float = 1.25f,
    val firstLineIndentChars: Float = 0f,
    val spaceBeforePt: Float = 0f,
    val spaceAfterPt: Float = 0f,
)

/**
 * 文字框（坐标用 PDF 点，原点左上，导出时 y 翻转）。
 *
 * **富文本**：`runs` 描述每段文字的字体/字重/字号/颜色，支持「选中部分文字单独调样式」。
 * 斜体是整框级属性（PDF 与预览都用剪切变换实现，不做逐字）。
 */
data class TextBox(
    val id: String = UUID.randomUUID().toString(),
    val xPt: Float,
    val yPt: Float,
    val wPt: Float,
    val hPt: Float,
    val text: String = "",
    /** 空列表 = 全文使用默认样式 */
    val runs: List<StyleRun> = emptyList(),
    /**
     * 「输入样式」：没有选区时调整样式**只影响后续输入**，不改已有文字。
     * 非 null 时优先于「继承前一个字符」的规则。
     */
    val pendingStyle: RunStyle? = null,
    /** 整框斜体 */
    val italic: Boolean = false,
    val align: TextAlign = TextAlign.LEFT,
    /** 行距倍数（1.0 / 1.15 / 1.25 / 1.5 / 2.0 …），默认 1.25 */
    val lineSpacing: Float = 1.25f,
    /** 首行缩进（按当前字号折算的字符数，0 表示不缩进） */
    val firstLineIndentChars: Float = 0f,
    /** 段前间距（pt，只在段落之间生效） */
    val spaceBeforePt: Float = 0f,
    /** 段后间距（pt） */
    val spaceAfterPt: Float = 0f,
    /** 每个段落的覆盖样式（下标 = 段号，按 \n 分段）；缺省用上面的默认值 */
    val paraStyles: List<ParaStyle> = emptyList(),
    /** 无选区时调整排版 → 只影响之后的输入，不动已有文字 */
    val pendingPara: ParaStyle? = null,
) {

    /** 段落数（空文本算 1 段） */
    fun paragraphCount(): Int = text.count { it == '\n' } + 1

    /** 某字符位置属于第几段（0 基） */
    fun paragraphIndexAt(pos: Int): Int {
        val p = pos.coerceIn(0, text.length)
        var idx = 0
        for (i in 0 until p) if (text[i] == '\n') idx++
        return idx
    }

    /** 某段的字符范围（不含换行符） */
    fun paragraphRange(index: Int): IntRange {
        var start = 0
        var idx = 0
        while (idx < index) {
            val nl = text.indexOf('\n', start)
            if (nl < 0) return IntRange.EMPTY
            start = nl + 1
            idx++
        }
        val nl = text.indexOf('\n', start)
        val end = if (nl < 0) text.length else nl
        return if (end <= start) IntRange.EMPTY else start..(end - 1)
    }

    /** 默认段落样式（来自整框字段） */
    fun defaultPara(): ParaStyle =
        ParaStyle(align, lineSpacing, firstLineIndentChars, spaceBeforePt, spaceAfterPt)

    fun paraStyleOf(index: Int): ParaStyle = paraStyles.getOrNull(index) ?: defaultPara()

    /** 补齐到句子数长度的段落样式列表 */
    fun normalizedParaStyles(): List<ParaStyle> =
        (0 until paragraphCount()).map { paraStyleOf(it) }

    /** 是否每段都是同样的样式（用于决定是否走整框快速路径） */
    fun uniformPara(): ParaStyle? {
        val list = normalizedParaStyles()
        val first = list.firstOrNull() ?: return null
        return if (list.all { it == first }) first else null
    }
    /** 规范化后的样式区间：完整覆盖 [0, text.length)，相邻同样式已合并 */
    fun normalizedRuns(): List<StyleRun> = TextRuns.normalize(text, runs)

    /** 某个字符位置的样式 */
    fun styleAt(index: Int): RunStyle {
        val i = index.coerceIn(0, (text.length - 1).coerceAtLeast(0))
        return normalizedRuns().firstOrNull { i >= it.start && i < it.end }?.style ?: RunStyle()
    }

    /** 首个样式（用于样式面板回显） */
    fun firstStyle(): RunStyle = normalizedRuns().firstOrNull()?.style ?: RunStyle()
}

/** 富文本区间操作 */
object TextRuns {

    val DEFAULT = RunStyle()

    /** 保证覆盖全文、无重叠、已合并 */
    fun normalize(text: String, runs: List<StyleRun>): List<StyleRun> {
        if (text.isEmpty()) return listOf(StyleRun(0, 0, runs.firstOrNull()?.style ?: DEFAULT))
        val sorted = runs
            .filter { it.end > it.start }
            .map {
                StyleRun(
                    it.start.coerceIn(0, text.length),
                    it.end.coerceIn(0, text.length),
                    it.style,
                )
            }
            .filter { it.end > it.start }
            .sortedBy { it.start }
            // 去掉重叠
            .fold(ArrayList<StyleRun>()) { acc, r ->
                if (acc.isEmpty()) acc.add(r)
                else {
                    val last = acc.last()
                    if (r.start < last.end) {
                        if (r.end > last.end) acc[acc.size - 1] = last.copy(end = r.end)
                    } else acc.add(r)
                }
                acc
            }

        // 补空缺
        val filled = ArrayList<StyleRun>()
        var cursor = 0
        for (r in sorted) {
            if (r.start > cursor) filled.add(StyleRun(cursor, r.start, DEFAULT))
            filled.add(r)
            cursor = r.end
        }
        if (cursor < text.length) filled.add(StyleRun(cursor, text.length, DEFAULT))

        // 合并相邻同样式
        val merged = ArrayList<StyleRun>()
        for (r in filled) {
            val last = merged.lastOrNull()
            if (last != null && last.style == r.style && last.end == r.start) {
                merged[merged.size - 1] = last.copy(end = r.end)
            } else merged.add(r)
        }
        return merged
    }

    /** 对 [start, end) 应用样式变换，返回新的区间列表 */
    fun applyToRange(
        text: String,
        runs: List<StyleRun>,
        start: Int,
        end: Int,
        transform: (RunStyle) -> RunStyle,
    ): List<StyleRun> {
        if (text.isEmpty()) return emptyList()
        val s = start.coerceIn(0, text.length)
        val e = end.coerceIn(0, text.length)
        if (e <= s) return normalize(text, runs)

        val src = normalize(text, runs)
        val out = ArrayList<StyleRun>()
        for (r in src) {
            when {
                r.end <= s || r.start >= e -> out.add(r)
                else -> {
                    if (r.start < s) out.add(StyleRun(r.start, s, r.style))
                    val from = maxOf(r.start, s)
                    val to = minOf(r.end, e)
                    out.add(StyleRun(from, to, transform(r.style)))
                    if (r.end > e) out.add(StyleRun(e, r.end, r.style))
                }
            }
        }
        return normalize(text, out)
    }

    /**
     * 文字增删后调整样式区间。
     *
     * 用「公共前缀 + 公共后缀」定位改动段：
     * - 前缀 [0, p) 样式原样保留
     * - 改动段新插入的字，继承插入点**前一个字符**的样式
     * - 后缀整体按 (新增 - 删除) 平移
     */
    fun adjustAfterEdit(
        oldText: String,
        oldRuns: List<StyleRun>,
        newText: String,
        typingStyle: RunStyle? = null,
    ): List<StyleRun> {
        if (oldText.isEmpty()) {
            val st = typingStyle ?: oldRuns.firstOrNull()?.style ?: DEFAULT
            if (newText.isEmpty()) return listOf(StyleRun(0, 0, st))
            return listOf(StyleRun(0, newText.length, st))
        }
        if (newText.isEmpty()) {
            // 删光了也要把样式留住，否则再输入会退回默认 14pt
            val st = typingStyle ?: oldRuns.firstOrNull()?.style ?: DEFAULT
            return listOf(StyleRun(0, 0, st))
        }
        val src = normalize(oldText, oldRuns)

        var p = 0
        val minLen = minOf(oldText.length, newText.length)
        while (p < minLen && oldText[p] == newText[p]) p++

        var s = 0
        while (s < minLen - p && oldText[oldText.length - 1 - s] == newText[newText.length - 1 - s]) s++

        val removed = oldText.length - p - s
        val added = newText.length - p - s
        if (removed <= 0 && added <= 0) return src

        val probe = (p - 1).coerceAtLeast(0)
        val insertStyle = typingStyle
            ?: src.firstOrNull { probe >= it.start && probe < it.end }?.style
            ?: src.firstOrNull()?.style ?: DEFAULT

        val out = ArrayList<StyleRun>()
        for (r in src) {
            if (r.start >= p) break
            out.add(StyleRun(r.start, minOf(r.end, p), r.style))
        }
        if (added > 0) out.add(StyleRun(p, p + added, insertStyle))

        val shift = added - removed
        val suffixFrom = p + removed
        for (r in src) {
            if (r.end <= suffixFrom) continue
            val ns = maxOf(r.start, suffixFrom) + shift
            val ne = r.end + shift
            if (ne > ns) out.add(StyleRun(ns, ne, r.style))
        }
        return normalize(newText, out)
    }
    private fun styleBeforeIndex(runs: List<StyleRun>, index: Int): RunStyle {
        if (runs.isEmpty()) return DEFAULT
        val i = (index - 1).coerceAtLeast(0)
        return runs.firstOrNull { i >= it.start && i < it.end }?.style ?: runs.first().style
    }

    private fun commonPrefix(a: String, b: String): Int {
        val n = minOf(a.length, b.length)
        var i = 0
        while (i < n && a[i] == b[i]) i++
        return i
    }
}

/** 图片元素（归一化坐标，便于跨页复制） */
data class ImageItem(
    val id: String = UUID.randomUUID().toString(),
    val source: java.io.File,
    val cx: Float,
    val cy: Float,
    val wNorm: Float,
    val hNorm: Float,
    val rotationDeg: Float = 0f,
)

/** 白板的一页 */
data class WbPage(
    val id: String = UUID.randomUUID().toString(),
    val kind: PageKind = PageKind.BLANK,
    val widthPt: Float,
    val heightPt: Float,
    /** 模式 B：这一页对应源 PDF 的第几页（kind == ORIGINAL 时有效） */
    val sourcePageIndex: Int = -1,
    val texts: List<TextBox> = emptyList(),
    val images: List<ImageItem> = emptyList(),
    val strokes: List<com.angler.pdftool.core.ink.InkStroke> = emptyList(),
) {
    val sizeLabel: String get() = PageSizes.labelOf(widthPt, heightPt)
}

/** 文档来源 */
sealed interface DocSource {
    /** 模式 A：完全新建 */
    data object Blank : DocSource

    /** 模式 B：插入到已有 PDF */
    data class InsertInto(
        val sourceFile: java.io.File,
        val sourceUri: String,
        /** 原 PDF 第几页之前插入（0..pageCount） */
        val insertIndex: Int,
        val sourcePageCount: Int,
        /** 原 PDF 各页尺寸（用于原页布局与默认插入尺寸） */
        val pageSizes: List<PageSizePt> = emptyList(),
    ) : DocSource

    /** 页面尺寸（pt） */
    data class PageSizePt(val widthPt: Float, val heightPt: Float)
}

/** 整个白板文档 */
data class WhiteboardDocument(
    val source: DocSource = DocSource.Blank,
    val pages: List<WbPage> = emptyList(),
    val currentIndex: Int = 0,
) {
    val pageCount: Int get() = pages.size
    val current: WbPage? get() = pages.getOrNull(currentIndex)
    val editablePageCount: Int get() = pages.count { it.kind == PageKind.BLANK }

    companion object {
        /** 可编辑白板页上限（原 PDF 页不计入） */
        const val MAX_PAGES = 50
        /** 单次插入页数上限 */
        const val MAX_INSERT_PAGES = 20

        fun createBlank(widthPt: Float, heightPt: Float): WhiteboardDocument =
            WhiteboardDocument(
                pages = listOf(WbPage(widthPt = widthPt, heightPt = heightPt)),
                currentIndex = 0,
            )
    }
}

/**
 * 页面尺寸预设与换算。
 */
object PageSizes {

    data class Preset(val label: String, val widthPt: Float, val heightPt: Float)

    val presets: List<Preset> = listOf(
        Preset("A4", 595.28f, 841.89f),
        Preset("A5", 419.53f, 595.28f),
        Preset("A3", 841.89f, 1190.55f),
        Preset("Letter", 612f, 792f),
        Preset("Legal", 612f, 1008f),
        Preset("B5", 498.90f, 708.66f),
    )

    const val MIN_PT = 50f
    const val MAX_PT = 2000f

    fun findPreset(widthPt: Float, heightPt: Float): Preset? =
        presets.firstOrNull {
            (kotlin.math.abs(it.widthPt - widthPt) < 1f && kotlin.math.abs(it.heightPt - heightPt) < 1f) ||
                (kotlin.math.abs(it.widthPt - heightPt) < 1f && kotlin.math.abs(it.heightPt - widthPt) < 1f)
        }

    fun labelOf(widthPt: Float, heightPt: Float): String {
        val p = findPreset(widthPt, heightPt)
        return if (p == null) {
            "%.0f×%.0fmm".format(widthPt / 72f * 25.4f, heightPt / 72f * 25.4f)
        } else {
            val landscape = widthPt > heightPt
            p.label + if (landscape) "横" else ""
        }
    }

    fun mmToPt(mm: Float): Float = mm / 25.4f * 72f
    fun inchToPt(inch: Float): Float = inch * 72f
    fun ptToMm(pt: Float): Float = pt / 72f * 25.4f

    fun isValid(w: Float, h: Float): Boolean =
        w in MIN_PT..MAX_PT && h in MIN_PT..MAX_PT
}