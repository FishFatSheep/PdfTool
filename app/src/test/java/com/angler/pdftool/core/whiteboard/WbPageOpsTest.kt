package com.angler.pdftool.core.whiteboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 白板多页操作（批次 2）。
 *
 * 纯函数，覆盖：加页 / 复制 / 删除 / 移动 / 切页 / 上限 / 页码标签。
 */
class WbPageOpsTest {

    private fun doc(pages: Int = 1, current: Int = 0): WhiteboardDocument {
        val list = (1..pages).map { i ->
            WbPage(widthPt = 595f, heightPt = 841f, texts = listOf(
                TextBox(xPt = 10f, yPt = 10f, wPt = 100f, hPt = 50f, text = "P$i")
            ))
        }
        return WhiteboardDocument(pages = list, currentIndex = current)
    }

    // ---------------------------------------------------------------- 加页

    @Test
    fun `加页插在当前页之后并切过去`() {
        val d = doc(3, current = 0)
        val next = WbPageOps.addPage(d)!!
        assertEquals(4, next.pageCount)
        assertEquals("应切到新页", 1, next.currentIndex)
        assertEquals("新页沿用当前页尺寸", d.pages[0].widthPt, next.pages[1].widthPt, 0.01f)
        assertTrue("新页是空的", next.pages[1].texts.isEmpty())
    }

    @Test
    fun `加页保留原有页顺序`() {
        val d = doc(3, current = 1)
        val next = WbPageOps.addPage(d)!!
        assertEquals("P1", next.pages[0].texts[0].text)
        assertEquals("P2", next.pages[1].texts[0].text)
        assertTrue(next.pages[2].texts.isEmpty())
        assertEquals("P3", next.pages[3].texts[0].text)
    }

    @Test
    fun `达到 50 页上限后不能再加`() {
        val d = doc(WhiteboardDocument.MAX_PAGES, current = 0)
        assertNull(WbPageOps.addPage(d))
        assertNull(WbPageOps.duplicatePage(d))
    }

    // ---------------------------------------------------------------- 复制

    @Test
    fun `复制页内容一致但 id 全新`() {
        val d = doc(2, current = 0)
        val next = WbPageOps.duplicatePage(d)!!
        assertEquals(3, next.pageCount)
        val orig = d.pages[0]
        val copy = next.pages[1]
        assertEquals(orig.texts.size, copy.texts.size)
        assertEquals(orig.texts[0].text, copy.texts[0].text)
        assertNotEquals("页 id 应不同", orig.id, copy.id)
        assertNotEquals("文字框 id 应不同", orig.texts[0].id, copy.texts[0].id)
    }

    @Test
    fun `复制页后可独立编辑`() {
        var d = doc(1)
        d = WbPageOps.duplicatePage(d)!!
        // 只改副本
        val copy = d.pages[d.currentIndex]
        d = d.copy(
            pages = d.pages.mapIndexed { i, p ->
                if (i == d.currentIndex) p.copy(texts = copy.texts.map { it.copy(text = "副本") }) else p
            }
        )
        assertEquals("副本", d.pages[d.currentIndex].texts[0].text)
        assertEquals("原页不受影响", "P1", d.pages[0].texts[0].text)
    }

    // ---------------------------------------------------------------- 删除

    @Test
    fun `删除当前页并夹紧页码`() {
        val d = doc(3, current = 2)
        val next = WbPageOps.deletePage(d)!!
        assertEquals(2, next.pageCount)
        assertEquals("删末页后页码夹到最后一页", 1, next.currentIndex)
    }

    @Test
    fun `只剩一页时不能删`() {
        assertNull(WbPageOps.deletePage(doc(1)))
    }

    // ---------------------------------------------------------------- 移动

    @Test
    fun `页左移右移`() {
        val d = doc(3, current = 1)
        val left = WbPageOps.movePage(d, -1)!!
        assertEquals(0, left.currentIndex)
        assertEquals("P2", left.pages[0].texts[0].text)
        assertEquals("P1", left.pages[1].texts[0].text)

        val right = WbPageOps.movePage(left, 1)!!
        assertEquals(1, right.currentIndex)
        assertEquals("P1", right.pages[0].texts[0].text)
    }

    @Test
    fun `边界移动返回 null`() {
        assertNull(WbPageOps.movePage(doc(3, current = 0), -1))
        assertNull(WbPageOps.movePage(doc(3, current = 2), 1))
    }

    // ---------------------------------------------------------------- 切页

    @Test
    fun `切页与越界保护`() {
        val d = doc(3, current = 0)
        val next = WbPageOps.gotoPage(d, 2)!!
        assertEquals(2, next.currentIndex)
        assertNull("切到当前页无变化", WbPageOps.gotoPage(d, 0))
        assertNull("越界返回 null", WbPageOps.gotoPage(d, 9))
    }

    // ---------------------------------------------------------------- 页码标签

    @Test
    fun `页码标签`() {
        assertEquals("1/3", WbPageOps.indicator(doc(3, current = 0)))
        assertEquals("3/3", WbPageOps.indicator(doc(3, current = 2)))
        assertEquals("1/1", WbPageOps.indicator(doc(1)))
    }

    // ---------------------------------------------------------------- 跨页移动

    @Test
    fun `文字框移动到其他页`() {
        val d = doc(2, current = 0)
        val textId = d.pages[0].texts[0].id
        val next = WbPageOps.moveTextToPage(d, textId, 1)!!
        assertTrue("源页已移除", next.pages[0].texts.isEmpty())
        assertEquals("P1", next.pages[1].texts.last().text)
    }

    @Test
    fun `跨页移动越界返回 null`() {
        val d = doc(2, current = 0)
        assertNull(WbPageOps.moveTextToPage(d, d.pages[0].texts[0].id, 5))
        assertNull(WbPageOps.moveTextToPage(d, "不存在", 1))
    }

    // ---------------------------------------------------------------- 混合尺寸

    @Test
    fun `不同页可以有不同的尺寸`() {
        val d = WhiteboardDocument(
            pages = listOf(
                WbPage(widthPt = 595.28f, heightPt = 841.89f),
                WbPage(widthPt = 419.53f, heightPt = 595.28f),
                WbPage(widthPt = 841.89f, heightPt = 1190.55f),
            ),
        )
        assertEquals(3, d.pageCount)
        assertNotEquals(d.pages[0].widthPt, d.pages[1].widthPt)
        assertEquals("A4", PageSizes.labelOf(d.pages[0].widthPt, d.pages[0].heightPt))
        assertEquals("A5", PageSizes.labelOf(d.pages[1].widthPt, d.pages[1].heightPt))
        assertEquals("A3", PageSizes.labelOf(d.pages[2].widthPt, d.pages[2].heightPt))
    }
}