package com.angler.pdftool.ui.whiteboard

import android.text.Spannable
import android.text.SpannableString
import android.text.style.AlignmentSpan
import android.text.style.LeadingMarginSpan
import android.text.style.LineHeightSpan
import com.angler.pdftool.core.whiteboard.ParaStyle
import com.angler.pdftool.core.whiteboard.TextAlign
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 段落 Span 写入的回归测试。
 *
 * 背景（真实崩溃）：
 * ```
 * java.lang.RuntimeException: PARAGRAPH span must end at paragraph boundary (4 follows 哈)
 *     at android.text.SpannableStringBuilder.setSpan
 *     at WhiteboardActivity.applySpans
 *     at WhiteboardActivity$createBoxView$4.afterTextChanged   // 输入换行时
 * ```
 *
 * 原因是用 `SPAN_PARAGRAPH` 打段落 span，而 Android 对该标志有断言：
 * **span 结束位置的前一个字符必须是换行符**。输入法换行 / 组合输入的中途状态
 * 经常不满足 → setSpan 直接抛异常。
 *
 * 现在改用 `SPAN_EXCLUSIVE_EXCLUSIVE`，这组测试保证换行场景不再崩。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class WbParaSpansTest {

    private fun apply(
        text: String,
        targetText: String = text,
        style: ParaStyle = ParaStyle(),
        scale: Float = 2f,
    ): Spannable {
        val sp = SpannableString(targetText)
        WbParaSpans.apply(sp, text, { style }, { 14f }, scale)
        return sp
    }

    @Test
    fun `含换行时不崩溃且段落 span 数量正确`() {
        val text = "哈哈\n换行\n第三段"
        val sp = apply(text)
        // 3 段 → 3 组 span（对齐 + 行距，没有缩进所以只有 2 类）
        val align = sp.getSpans(0, sp.length, AlignmentSpan::class.java)
        val spacing = sp.getSpans(0, sp.length, LineHeightSpan::class.java)
        assertEquals("对齐 span 应覆盖 3 段", 3, align.size)
        assertEquals("行距 span 应覆盖 3 段", 3, spacing.size)
    }

    @Test
    fun `行尾换行不崩溃`() {
        apply("中文\n")
        apply("\n")
        apply("a\nb\n")
        apply("\n\n\n")
    }

    @Test
    fun `空文本不崩溃`() {
        val sp = apply("")
        assertEquals(0, sp.length)
    }

    @Test
    fun `目标文本比模型短时不崩溃`() {
        // 模拟输入法组合中：model 已有换行，Editable 还没同步成长度
        val sp = SpannableString("哈哈")
        WbParaSpans.apply(sp, "哈哈\n换行", { ParaStyle() }, { 14f }, 1f)
        assertTrue(sp.length == 2)
    }

    @Test
    fun `目标文本比模型长时不崩溃`() {
        val sp = SpannableString("哈哈\n换行\n多出来的")
        WbParaSpans.apply(sp, "哈哈\n换行", { ParaStyle() }, { 14f }, 1f)
        assertTrue(sp.length > 0)
    }

    @Test
    fun `居中与右对齐分别写入`() {
        val center = apply("a\nb", style = ParaStyle(align = TextAlign.CENTER))
        val spans = center.getSpans(0, center.length, AlignmentSpan::class.java)
        assertTrue(spans.isNotEmpty())
        assertEquals(android.text.Layout.Alignment.ALIGN_CENTER, spans[0].alignment)

        val right = apply("a\nb", style = ParaStyle(align = TextAlign.RIGHT))
        val rSpans = right.getSpans(0, right.length, AlignmentSpan::class.java)
        assertEquals(android.text.Layout.Alignment.ALIGN_OPPOSITE, rSpans[0].alignment)
    }

    @Test
    fun `首行缩进写入 LeadingMarginSpan`() {
        val sp = apply("缩进行", style = ParaStyle(firstLineIndentChars = 2f))
        val margins = sp.getSpans(0, sp.length, LeadingMarginSpan::class.java)
        assertEquals("两字符缩进应产生 span", 1, margins.size)
        val std = margins[0] as LeadingMarginSpan.Standard
        // 2 字 × 14pt × scale(2) = 56
        assertEquals(56, std.getLeadingMargin(true))
    }

    @Test
    fun `无缩进时不写 LeadingMarginSpan`() {
        val sp = apply("无缩进", style = ParaStyle(firstLineIndentChars = 0f))
        assertEquals(0, sp.getSpans(0, sp.length, LeadingMarginSpan::class.java).size)
    }

    @Test
    fun `每段可独立设置对齐`() {
        val text = "左\n中\n右"
        val sp = SpannableString(text)
        val styles = listOf(
            ParaStyle(align = TextAlign.LEFT),
            ParaStyle(align = TextAlign.CENTER),
            ParaStyle(align = TextAlign.RIGHT),
        )
        WbParaSpans.apply(sp, text, { i -> styles[i] }, { 14f }, 1f)
        val spans = sp.getSpans(0, sp.length, AlignmentSpan::class.java)
        assertEquals(3, spans.size)
        val byStart = spans.sortedBy { sp.getSpanStart(it) }
        assertEquals(android.text.Layout.Alignment.ALIGN_NORMAL, byStart[0].alignment)
        assertEquals(android.text.Layout.Alignment.ALIGN_CENTER, byStart[1].alignment)
        assertEquals(android.text.Layout.Alignment.ALIGN_OPPOSITE, byStart[2].alignment)
    }
}