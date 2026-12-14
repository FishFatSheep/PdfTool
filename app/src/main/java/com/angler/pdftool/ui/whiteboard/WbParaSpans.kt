package com.angler.pdftool.ui.whiteboard

import android.text.Layout
import android.text.Spannable
import android.text.style.AlignmentSpan
import android.text.style.LeadingMarginSpan
import android.text.style.LineHeightSpan
import com.angler.pdftool.core.whiteboard.ParaStyle
import com.angler.pdftool.core.whiteboard.TextAlign

/**
 * 把段落样式（对齐 / 行距 / 首行缩进）写成 Android Span。
 *
 * 抽成独立对象是为了能单测 —— 曾经因为用 `SPAN_PARAGRAPH` 导致
 * 输入换行时崩溃：
 *
 * ```
 * RuntimeException: PARAGRAPH span must end at paragraph boundary (4 follows 哈)
 * ```
 *
 * Android 对 `SPAN_PARAGRAPH` 有额外断言：span 的**结束位置前一个字符必须是换行符**。
 * 输入法组合输入 / 换行的中途状态经常不满足，于是崩在 setSpan。
 * 改用 `SPAN_EXCLUSIVE_EXCLUSIVE`：Layout 依然会应用段落样式，且不做边界断言。
 */
internal object WbParaSpans {

    fun apply(
        target: Spannable,
        text: String,
        styleOf: (Int) -> ParaStyle,
        sizeAt: (Int) -> Float,
        scale: Float,
        skipLineSpacing: Boolean = false,
    ) {
        if (target.isEmpty()) return
        var idx = 0
        var start = 0
        while (start <= text.length) {
            val nl = text.indexOf('\n', start)
            // 段落 span 含换行符，覆盖完整段落跨度
            val end = if (nl < 0) text.length else nl + 1
            val e = end.coerceAtMost(target.length)
            val s = start.coerceIn(0, e)
            if (e > s) {
                val ps = styleOf(idx)

                safe { target.setSpan(AlignmentSpan.Standard(alignmentOf(ps.align)), s, e, FLAGS) }

                if (ps.firstLineIndentChars > 0f) {
                    val probe = minOf(s, (text.length - 1).coerceAtLeast(0))
                    val px = (ps.firstLineIndentChars * sizeAt(probe) * scale).toInt()
                    if (px > 0) {
                        safe { target.setSpan(LeadingMarginSpan.Standard(px, 0), s, e, FLAGS) }
                    }
                }

                if (!skipLineSpacing) {
                    safe { target.setSpan(LineSpacingSpan(ps.lineSpacing), s, e, FLAGS) }
                }
            }
            if (nl < 0) break
            idx++
            start = end
        }
    }

    private val FLAGS = Spannable.SPAN_EXCLUSIVE_EXCLUSIVE

    private inline fun safe(block: () -> Unit) {
        runCatching { block() }
    }

    private fun alignmentOf(align: TextAlign): Layout.Alignment = when (align) {
        TextAlign.CENTER -> Layout.Alignment.ALIGN_CENTER
        TextAlign.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
        else -> Layout.Alignment.ALIGN_NORMAL
    }

    /**
     * 段落行距。Android 的 `setLineSpacing` 是整框的，这里逐段控制。
     * 默认行高 ≈ 字号 × 1.17，所以倍数要除以 1.17 才能和导出对齐。
     */
    internal class LineSpacingSpan(private val mult: Float) : LineHeightSpan {
        override fun chooseHeight(
            text: CharSequence?,
            start: Int,
            end: Int,
            spanstartv: Int,
            lineHeight: Int,
            fm: android.graphics.Paint.FontMetricsInt,
        ) {
            val base = fm.descent - fm.ascent
            if (base <= 0) return
            val target = (base * mult / 1.17f).toInt()
            val extra = target - base
            if (extra <= 0) return
            // 上下对称扩展：文字基线位置保持居中，光标不会被单边撑高
            val half = extra / 2
            fm.ascent -= half
            fm.top -= half
            fm.descent += extra - half
            fm.bottom += extra - half
        }
    }
}