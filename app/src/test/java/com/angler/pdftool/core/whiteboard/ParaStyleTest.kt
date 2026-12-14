package com.angler.pdftool.core.whiteboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 段落（排版）逻辑：段落划分、段落样式查表、编辑后段落数变化。
 */
class ParaStyleTest {

    private fun box(text: String, paras: List<ParaStyle> = emptyList()) =
        TextBox(xPt = 0f, yPt = 0f, wPt = 100f, hPt = 50f, text = text, paraStyles = paras)

    @Test
    fun `段落数按换行符划分`() {
        assertEquals(1, box("").paragraphCount())
        assertEquals(1, box("abc").paragraphCount())
        assertEquals(2, box("a\nb").paragraphCount())
        assertEquals(3, box("a\n\nb").paragraphCount())
        assertEquals(2, box("a\n").paragraphCount())
    }

    @Test
    fun `字符位置映射到段号`() {
        val b = box("ab\ncd\nef")
        assertEquals(0, b.paragraphIndexAt(0))
        assertEquals(0, b.paragraphIndexAt(1))
        assertEquals(1, b.paragraphIndexAt(3))   // 'c'
        assertEquals(2, b.paragraphIndexAt(6))   // 'e'
        assertEquals(2, b.paragraphIndexAt(99))  // 越界夹紧
    }

    @Test
    fun `段落字符范围不含换行符`() {
        val b = box("ab\ncd")
        assertEquals(0..1, b.paragraphRange(0))
        assertEquals(3..4, b.paragraphRange(1))
        assertEquals(true, b.paragraphRange(5).isEmpty())
    }

    @Test
    fun `空段落范围为空`() {
        val b = box("ab\n\ncd")
        assertTrue(b.paragraphRange(1).isEmpty())
    }

    @Test
    fun `未设置的段落使用整框默认样式`() {
        val b = TextBox(
            xPt = 0f, yPt = 0f, wPt = 100f, hPt = 50f,
            text = "a\nb\nc",
            align = TextAlign.CENTER,
            lineSpacing = 2f,
        )
        val styles = b.normalizedParaStyles()
        assertEquals(3, styles.size)
        assertTrue(styles.all { it.align == TextAlign.CENTER && it.lineSpacing == 2f })
    }

    @Test
    fun `逐段覆盖样式生效`() {
        val b = TextBox(
            xPt = 0f, yPt = 0f, wPt = 100f, hPt = 50f,
            text = "a\nb\nc",
            paraStyles = listOf(
                ParaStyle(align = TextAlign.LEFT, lineSpacing = 1.25f),
                ParaStyle(align = TextAlign.CENTER, lineSpacing = 2f),
                ParaStyle(align = TextAlign.RIGHT, lineSpacing = 1.5f),
            ),
        )
        assertEquals(TextAlign.LEFT, b.paraStyleOf(0).align)
        assertEquals(TextAlign.CENTER, b.paraStyleOf(1).align)
        assertEquals(2f, b.paraStyleOf(1).lineSpacing, 0.01f)
        assertEquals(TextAlign.RIGHT, b.paraStyleOf(2).align)
    }

    @Test
    fun `全部段落同样式时 uniformPara 返回该样式`() {
        val b = TextBox(
            xPt = 0f, yPt = 0f, wPt = 100f, hPt = 50f,
            text = "a\nb",
            paraStyles = listOf(ParaStyle(), ParaStyle()),
        )
        assertEquals(ParaStyle(), b.uniformPara())

        val mixed = b.copy(paraStyles = listOf(ParaStyle(), ParaStyle(align = TextAlign.CENTER)))
        assertNull(mixed.uniformPara())
    }

    @Test
    fun `待生效段落样式独立于已有段落`() {
        val b = TextBox(
            xPt = 0f, yPt = 0f, wPt = 100f, hPt = 50f,
            text = "a\nb",
            pendingPara = ParaStyle(lineSpacing = 2f),
        )
        // 已有段落仍是默认 1.25
        assertEquals(1.25f, b.paraStyleOf(0).lineSpacing, 0.01f)
        assertEquals(1.25f, b.paraStyleOf(1).lineSpacing, 0.01f)
        // 待生效样式独立保存
        assertEquals(2f, b.pendingPara!!.lineSpacing, 0.01f)
    }
}