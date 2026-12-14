package com.angler.pdftool.core.whiteboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 模式 B：在已有 PDF 中插入白板页（批次 3）。
 */
class WbInsertPlanTest {

    private val a4 = WbInsertPlan.PageSizePtChoice(595.28f, 841.89f)
    private val a5 = WbInsertPlan.PageSizePtChoice(419.53f, 595.28f)

    private fun sizes(n: Int, size: WbInsertPlan.PageSizePtChoice = a5) =
        List(n) { size }

    private fun build(
        pageCount: Int = 3,
        after: Int = 0,
        blankCount: Int = 2,
        blank: WbInsertPlan.PageSizePtChoice = a4,
        pageSizes: List<WbInsertPlan.PageSizePtChoice>? = null,
    ): WhiteboardDocument = WbInsertPlan.build(
        sourceFile = File("/tmp/src.pdf"),
        sourceUri = "content://x",
        pageSizes = pageSizes ?: sizes(pageCount),
        config = WbInsertPlan.Config(after, blankCount, blank.widthPt, blank.heightPt),
    )

    // ---------------------------------------------------------------- 插入位置

    @Test
    fun `插到最前面`() {
        val doc = build(pageCount = 3, after = 0, blankCount = 2)
        assertEquals(5, doc.pageCount)
        assertEquals(PageKind.BLANK, doc.pages[0].kind)
        assertEquals(PageKind.BLANK, doc.pages[1].kind)
        assertEquals(PageKind.ORIGINAL, doc.pages[2].kind)
        assertEquals("原页序号保持", 0, doc.pages[2].sourcePageIndex)
        assertEquals("光标落在第一个插入页", 0, doc.currentIndex)
    }

    @Test
    fun `插到最后面`() {
        val doc = build(pageCount = 3, after = 3, blankCount = 1)
        assertEquals(4, doc.pageCount)
        assertEquals(PageKind.ORIGINAL, doc.pages[2].kind)
        assertEquals(PageKind.BLANK, doc.pages[3].kind)
        assertEquals(3, doc.currentIndex)
    }

    @Test
    fun `插到中间`() {
        val doc = build(pageCount = 3, after = 1, blankCount = 2)
        assertEquals(5, doc.pageCount)
        assertEquals(PageKind.ORIGINAL, doc.pages[0].kind)
        assertEquals(PageKind.BLANK, doc.pages[1].kind)
        assertEquals(PageKind.BLANK, doc.pages[2].kind)
        assertEquals(PageKind.ORIGINAL, doc.pages[3].kind)
        assertEquals("原第 2 页应排在第 4 位", 1, doc.pages[3].sourcePageIndex)
        assertEquals(1, doc.currentIndex)
    }

    // ---------------------------------------------------------------- 尺寸

    @Test
    fun `原页保留源尺寸、插入页用指定尺寸`() {
        val doc = build(
            pageCount = 2, after = 1, blankCount = 2,
            blank = a4, pageSizes = listOf(a5, a5),
        )
        assertEquals(419.53f, doc.pages[0].widthPt, 0.01f)
        assertEquals(595.28f, doc.pages[1].widthPt, 0.01f)
        assertEquals(595.28f, doc.pages[2].widthPt, 0.01f)
        assertEquals(419.53f, doc.pages[3].widthPt, 0.01f)
    }

    @Test
    fun `可编辑页数只算白板页`() {
        val doc = build(pageCount = 100, after = 10, blankCount = 3)
        assertEquals(103, doc.pageCount)
        assertEquals("原页不计入上限", 3, doc.editablePageCount)
    }

    // ---------------------------------------------------------------- 配置修正

    @Test
    fun `越界配置被夹紧`() {
        val fixed = WbInsertPlan.sanitize(
            WbInsertPlan.Config(insertAfterPage = 99, blankCount = 999, blankWidthPt = 1f, blankHeightPt = 1f),
            sourcePageCount = 5,
        )
        assertEquals(5, fixed.insertAfterPage)
        assertEquals(WhiteboardDocument.MAX_INSERT_PAGES, fixed.blankCount)
        assertTrue(fixed.blankWidthPt >= 50f)
    }

    @Test
    fun `负数配置被夹紧`() {
        val fixed = WbInsertPlan.sanitize(
            WbInsertPlan.Config(-5, 0, 600f, 800f),
            sourcePageCount = 5,
        )
        assertEquals(0, fixed.insertAfterPage)
        assertEquals(1, fixed.blankCount)
    }

    // ---------------------------------------------------------------- 默认尺寸

    @Test
    fun `默认插入尺寸取相邻原页`() {
        val s = listOf(a4, a5, a4)
        assertEquals("开头取第 1 页", 595.28f, WbInsertPlan.defaultInsertSize(s, 0).widthPt, 0.01f)
        assertEquals("第1页之后取第 1 页", 595.28f, WbInsertPlan.defaultInsertSize(s, 1).widthPt, 0.01f)
        assertEquals("第2页之后取第 2 页", 419.53f, WbInsertPlan.defaultInsertSize(s, 2).widthPt, 0.01f)
    }

    @Test
    fun `空尺寸表给 A4 兜底`() {
        assertEquals(595.28f, WbInsertPlan.defaultInsertSize(emptyList(), 0).widthPt, 0.01f)
    }

    // ---------------------------------------------------------------- 混合尺寸检测

    @Test
    fun `检测原 PDF 尺寸是否不统一`() {
        assertFalse(WbInsertPlan.hasMixedSizes(sizes(3, a4)))
        assertTrue(WbInsertPlan.hasMixedSizes(listOf(a4, a5)))
        assertFalse("一页不算混合", WbInsertPlan.hasMixedSizes(listOf(a4)))
    }

    // ---------------------------------------------------------------- 文档来源

    @Test
    fun `文档记录来源与各页尺寸`() {
        val doc = build(pageCount = 2, pageSizes = listOf(a4, a5))
        val src = doc.source as DocSource.InsertInto
        assertEquals(2, src.sourcePageCount)
        assertEquals(2, src.pageSizes.size)
        assertEquals(419.53f, src.pageSizes[1].widthPt, 0.01f)
    }

    // ---------------------------------------------------------------- 只读页保护

    @Test
    fun `插入后原页不能删除或复制`() {
        val doc = build(pageCount = 3, after = 3, blankCount = 1)
        val atOriginal = doc.copy(currentIndex = 0)
        assertEquals(PageKind.ORIGINAL, atOriginal.current!!.kind)
        assertEquals(null, WbPageOps.deletePage(atOriginal))
        assertEquals(null, WbPageOps.duplicatePage(atOriginal))
        assertEquals(null, WbPageOps.movePage(atOriginal, 1))
    }

    @Test
    fun `白板页仍可加页复制删除`() {
        val doc = build(pageCount = 2, after = 2, blankCount = 1)
        assertEquals(PageKind.BLANK, doc.current!!.kind)
        val added = WbPageOps.addPage(doc)!!
        assertEquals(4, added.pageCount)
        assertEquals(2, added.editablePageCount)

        val dup = WbPageOps.duplicatePage(doc)!!
        assertEquals(4, dup.pageCount)

        val del = WbPageOps.deletePage(doc)!!
        assertEquals(2, del.pageCount)
    }
}