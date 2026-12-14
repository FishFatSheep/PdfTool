package com.angler.pdftool.core.whiteboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 富文本样式区间逻辑（选区样式 / 编辑后区间调整）。
 *
 * 这些是「只改选中部分」的核心算法，用纯 JVM 单测覆盖，比真机手动选词可靠。
 */
class TextRunsTest {

    private fun styleAt(runs: List<StyleRun>, index: Int): RunStyle =
        runs.firstOrNull { index >= it.start && index < it.end }?.style ?: TextRuns.DEFAULT

    /** 区间必须无空隙、无重叠、完整覆盖 [0, len) */
    private fun assertCovers(text: String, runs: List<StyleRun>) {
        var cursor = 0
        for (r in runs) {
            assertEquals("区间应连续", cursor, r.start)
            assertTrue("区间长度应为正", r.end > r.start)
            cursor = r.end
        }
        assertEquals("区间应覆盖全文", text.length, cursor)
    }

    @Test
    fun `空区间时按默认样式覆盖全文`() {
        val runs = TextRuns.normalize("ABCD", emptyList())
        assertCovers("ABCD", runs)
        assertEquals(400, styleAt(runs, 0).weight)
    }

    @Test
    fun `选区加粗只影响选中字符`() {
        val text = "ABCDEF"
        val base = TextRuns.normalize(text, emptyList())
        val runs = TextRuns.applyToRange(text, base, 1, 3) { it.copy(weight = 700) }

        assertCovers(text, runs)
        assertEquals("A 不该变", 400, styleAt(runs, 0).weight)
        assertEquals("B 应变粗", 700, styleAt(runs, 1).weight)
        assertEquals("C 应变粗", 700, styleAt(runs, 2).weight)
        assertEquals("D 不该变", 400, styleAt(runs, 3).weight)
    }

    @Test
    fun `选区改字号与颜色互不影响其他属性`() {
        val text = "123456"
        val base = TextRuns.normalize(text, emptyList())
        val r1 = TextRuns.applyToRange(text, base, 0, 2) { it.copy(sizePt = 30f, colorArgb = 0xFFFF0000.toInt()) }
        val r2 = TextRuns.applyToRange(text, r1, 4, 6) { it.copy(family = com.angler.pdftool.core.font.FontProvider.Family.SERIF) }

        assertCovers(text, r2)
        assertEquals(30f, styleAt(r2, 0).sizePt, 0.01f)
        assertEquals(0xFFFF0000.toInt(), styleAt(r2, 1).colorArgb)
        assertEquals(14f, styleAt(r2, 3).sizePt, 0.01f)
        assertEquals(com.angler.pdftool.core.font.FontProvider.Family.SERIF, styleAt(r2, 4).family)
        assertEquals(com.angler.pdftool.core.font.FontProvider.Family.SANS, styleAt(r2, 3).family)
    }

    @Test
    fun `全部应用后应合并成一段`() {
        val text = "ABCD"
        val base = TextRuns.normalize(text, emptyList())
        val runs = TextRuns.applyToRange(text, base, 0, text.length) { it.copy(weight = 700) }
        assertEquals("全选后应合并为单段", 1, runs.size)
        assertEquals(700, runs[0].style.weight)
    }

    @Test
    fun `在末尾插入字符继承前一个字符样式`() {
        val old = "AB"
        val oldRuns = TextRuns.applyToRange(old, Tunnels.empty(old), 1, 2) { it.copy(weight = 700) }
        // 现在 A 常规、B 粗体
        val newRuns = TextRuns.adjustAfterEdit(old, oldRuns, "ABX")

        assertCovers("ABX", newRuns)
        assertEquals(400, styleAt(newRuns, 0).weight)
        assertEquals(700, styleAt(newRuns, 1).weight)
        assertEquals("新插入的字应继承前一个字符", 700, styleAt(newRuns, 2).weight)
    }

    @Test
    fun `在开头插入字符继承第一个字符样式`() {
        val old = "AB"
        val oldRuns = Tunnels.empty(old)
        val newRuns = TextRuns.adjustAfterEdit(old, oldRuns, "XAB")
        assertCovers("XAB", newRuns)
        assertEquals(400, styleAt(newRuns, 0).weight)
    }

    @Test
    fun `删除文字后区间仍完整覆盖`() {
        val old = "ABCDEF"
        // 粗体在 E、F 上（下标 4..6）
        val base = TextRuns.applyToRange(old, Tunnels.empty(old), 4, 6) { it.copy(weight = 700) }
        // 删掉 BCD → "AEF"，E/F 前移
        val newRuns = TextRuns.adjustAfterEdit(old, base, "AEF")
        assertCovers("AEF", newRuns)
        assertEquals(400, styleAt(newRuns, 0).weight)
        assertEquals("原来的粗体区 E 应保持", 700, styleAt(newRuns, 1).weight)
        assertEquals("原来的粗体区 F 应保持", 700, styleAt(newRuns, 2).weight)
    }

    @Test
    fun `删除被选中的粗体文字后剩余部分不受影响`() {
        val old = "ABCDEF"
        val base = TextRuns.applyToRange(old, Tunnels.empty(old), 2, 4) { it.copy(weight = 700) }
        // 删掉 BCD（含全部粗体）→ "AEF"
        val newRuns = TextRuns.adjustAfterEdit(old, base, "AEF")
        assertCovers("AEF", newRuns)
        assertEquals(400, styleAt(newRuns, 0).weight)
        assertEquals(400, styleAt(newRuns, 1).weight)
    }

    @Test
    fun `清空文字后样式必须保留`() {
        val old = "ABC"
        val styled = TextRuns.applyToRange(old, Tunnels.empty(old), 0, 3) {
            it.copy(sizePt = 30f, weight = 700)
        }
        // 删光：不能变成空列表，否则再输入会退回默认 14pt
        val newRuns = TextRuns.adjustAfterEdit(old, styled, "")
        assertTrue("必须保留一个零长度区间携带样式", newRuns.isNotEmpty())
        assertEquals(30f, newRuns.first().style.sizePt, 0.01f)
        assertEquals(700, newRuns.first().style.weight)
    }

    @Test
    fun `清空再输入沿用之前的样式`() {
        val old = "AB"
        val styled = TextRuns.applyToRange(old, Tunnels.empty(old), 0, 2) {
            it.copy(sizePt = 24f, colorArgb = 0xFF0000FF.toInt())
        }
        val emptied = TextRuns.adjustAfterEdit(old, styled, "")
        val retyped = TextRuns.adjustAfterEdit("", emptied, "新文字")
        assertCovers("新文字", retyped)
        assertEquals(24f, styleAt(retyped, 0).sizePt, 0.01f)
        assertEquals(0xFF0000FF.toInt(), styleAt(retyped, 1).colorArgb)
    }

    @Test
    fun `无选区时的输入样式优先于继承前一字符`() {
        val old = "AB"
        val styled = TextRuns.applyToRange(old, Tunnels.empty(old), 0, 2) { it.copy(weight = 400) }
        // 用户把「输入样式」设成粗体
        val newRuns = TextRuns.adjustAfterEdit(
            old, styled, "ABX",
            typingStyle = styled.first().style.copy(weight = 700),
        )
        assertCovers("ABX", newRuns)
        assertEquals("已有文字不受影响", 400, styleAt(newRuns, 1).weight)
        assertEquals("新输入使用输入样式", 700, styleAt(newRuns, 2).weight)
    }

    @Test
    fun `清空文字时优先使用输入样式`() {
        val old = "AB"
        val styled = Tunnels.empty(old)
        val newRuns = TextRuns.adjustAfterEdit(
            old, styled, "",
            typingStyle = RunStyle(sizePt = 36f),
        )
        assertEquals(36f, newRuns.first().style.sizePt, 0.01f)
    }

    @Test
    fun `从空框开始输入使用初始样式`() {
        val initial = listOf(StyleRun(0, 0, RunStyle(colorArgb = 0xFF00FF00.toInt())))
        val newRuns = TextRuns.adjustAfterEdit("", initial, "你好")
        assertCovers("你好", newRuns)
        assertEquals(0xFF00FF00.toInt(), styleAt(newRuns, 0).colorArgb)
    }

    /** 便捷构造：全文默认样式 */
    private object Tunnels {
        fun empty(text: String): List<StyleRun> = TextRuns.normalize(text, emptyList())
    }
}