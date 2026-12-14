package com.angler.pdftool.core.whiteboard

import java.util.UUID

/**
 * 白板页操作（纯函数，便于单测）。
 *
 * 所有函数都是「输入文档 → 返回新文档」，不满足条件时返回 null（调用方提示用户）。
 */
object WbPageOps {

    /** 新建页时沿用的尺寸（默认与当前页一致） */
    fun blankPageLike(page: WbPage): WbPage =
        WbPage(widthPt = page.widthPt, heightPt = page.heightPt)

    /** 当前页是否可编辑（原 PDF 页只读） */
    fun isEditable(doc: WhiteboardDocument): Boolean =
        doc.current?.kind == PageKind.BLANK

    /** 在当前位置之后插入一页；白板页超过上限返回 null */
    fun addPage(doc: WhiteboardDocument): WhiteboardDocument? {
        if (doc.editablePageCount >= WhiteboardDocument.MAX_PAGES) return null
        val cur = doc.current ?: return null
        val insertAt = doc.currentIndex + 1
        val pages = ArrayList(doc.pages)
        pages.add(insertAt, blankPageLike(cur))
        return doc.copy(pages = pages, currentIndex = insertAt)
    }

    /** 复制当前页（元素重新生成 id）；原页或超上限返回 null */
    fun duplicatePage(doc: WhiteboardDocument): WhiteboardDocument? {
        if (doc.editablePageCount >= WhiteboardDocument.MAX_PAGES) return null
        val cur = doc.current ?: return null
        if (cur.kind != PageKind.BLANK) return null
        val copy = cur.copy(
            id = UUID.randomUUID().toString(),
            texts = cur.texts.map { it.copy(id = UUID.randomUUID().toString()) },
            images = cur.images.map { it.copy(id = UUID.randomUUID().toString()) },
        )
        val insertAt = doc.currentIndex + 1
        val pages = ArrayList(doc.pages)
        pages.add(insertAt, copy)
        return doc.copy(pages = pages, currentIndex = insertAt)
    }

    /** 删除当前页：原 PDF 页只读；只剩一页、或删完没有白板页时返回 null */
    fun deletePage(doc: WhiteboardDocument): WhiteboardDocument? {
        val cur = doc.current ?: return null
        if (cur.kind != PageKind.BLANK) return null
        if (doc.pageCount <= 1) return null
        val pages = ArrayList(doc.pages)
        pages.removeAt(doc.currentIndex)
        val newIndex = doc.currentIndex.coerceIn(0, pages.size - 1)
        return doc.copy(pages = pages, currentIndex = newIndex)
    }

    /** 当前页与相邻页交换；原 PDF 页或到边界返回 null */
    fun movePage(doc: WhiteboardDocument, delta: Int): WhiteboardDocument? {
        val cur = doc.current ?: return null
        if (cur.kind != PageKind.BLANK) return null
        val from = doc.currentIndex
        // 目标页也必须是白板页（不能把白板页插到原页位置上打乱原页顺序）
        val neighbor = doc.pages.getOrNull(from + delta) ?: return null
        if (neighbor.kind != PageKind.BLANK) return null
        val to = from + delta
        if (from !in doc.pages.indices || to !in doc.pages.indices) return null
        val pages = ArrayList(doc.pages)
        val tmp = pages[from]
        pages[from] = pages[to]
        pages[to] = tmp
        return doc.copy(pages = pages, currentIndex = to)
    }

    /** 切换到某页（越界返回 null） */
    fun gotoPage(doc: WhiteboardDocument, index: Int): WhiteboardDocument? {
        if (index !in doc.pages.indices) return null
        if (index == doc.currentIndex) return null
        return doc.copy(currentIndex = index)
    }

    /** 跨页移动文字框（带目标页越界保护） */
    fun moveTextToPage(doc: WhiteboardDocument, textId: String, targetPage: Int): WhiteboardDocument? {
        if (targetPage !in doc.pages.indices) return null
        val from = doc.pages[doc.currentIndex]
        val box = from.texts.firstOrNull { it.id == textId } ?: return null
        if (targetPage == doc.currentIndex) return null
        val pages = doc.pages.toMutableList()
        pages[doc.currentIndex] = from.copy(texts = from.texts.filterNot { it.id == textId })
        val to = pages[targetPage]
        pages[targetPage] = to.copy(texts = to.texts + box)
        return doc.copy(pages = pages)
    }

    /** 页码标签，如 3/6；越界时给 1/1 */
    fun indicator(doc: WhiteboardDocument): String {
        val idx = doc.currentIndex.coerceIn(0, (doc.pageCount - 1).coerceAtLeast(0))
        return "${idx + 1}/${doc.pageCount.coerceAtLeast(1)}"
    }
}