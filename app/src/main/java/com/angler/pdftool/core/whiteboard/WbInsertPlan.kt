package com.angler.pdftool.core.whiteboard

import java.io.File

/**
 * 模式 B：在已有 PDF 的指定位置插入若干空白白板页。
 *
 * 纯逻辑，便于单测。生成后的文档页序：
 *
 * ```
 * [原 PDF 页 0..N-1]  [新插入的白板页 × blankCount]  [原 PDF 页 N..last]
 *                                    ↑ currentIndex 落在这里
 * ```
 */
object WbInsertPlan {

    /** 插入配置 */
    data class Config(
        /** 在第几页**之后**插入；0 = 最前面，pageCount = 最后面 */
        val insertAfterPage: Int,
        /** 插入几页白板 */
        val blankCount: Int,
        /** 白板页尺寸（默认取相邻原页） */
        val blankWidthPt: Float,
        val blankHeightPt: Float,
    )

    /** 修正越界配置（不抛异常，方便 UI 直接用） */
    fun sanitize(config: Config, sourcePageCount: Int): Config {
        val after = config.insertAfterPage.coerceIn(0, sourcePageCount.coerceAtLeast(0))
        val count = config.blankCount.coerceIn(1, WhiteboardDocument.MAX_INSERT_PAGES)
        return config.copy(
            insertAfterPage = after,
            blankCount = count,
            blankWidthPt = config.blankWidthPt.coerceAtLeast(50f),
            blankHeightPt = config.blankHeightPt.coerceAtLeast(50f),
        )
    }

    /**
     * 按配置生成文档。原页为只读 ORIGINAL 页，插入页为可编辑 BLANK 页。
     */
    fun build(
        sourceFile: File,
        sourceUri: String,
        pageSizes: List<PageSizePtChoice>,
        config: Config,
    ): WhiteboardDocument {
        val total = pageSizes.size
        val cfg = sanitize(config, total)

        val originals = pageSizes.mapIndexed { i, s ->
            WbPage(
                kind = PageKind.ORIGINAL,
                sourcePageIndex = i,
                widthPt = s.widthPt,
                heightPt = s.heightPt,
            )
        }

        val blanks = (0 until cfg.blankCount).map {
            WbPage(
                kind = PageKind.BLANK,
                widthPt = cfg.blankWidthPt,
                heightPt = cfg.blankHeightPt,
            )
        }

        val before = originals.take(cfg.insertAfterPage)
        val after = originals.drop(cfg.insertAfterPage)
        val pages = before + blanks + after

        return WhiteboardDocument(
            source = DocSource.InsertInto(
                sourceFile = sourceFile,
                sourceUri = sourceUri,
                insertIndex = cfg.insertAfterPage,
                sourcePageCount = total,
                pageSizes = pageSizes.map { DocSource.PageSizePt(it.widthPt, it.heightPt) },
            ),
            pages = pages,
            // 光标落在第一个插入的白板页
            currentIndex = before.size,
        )
    }

    /** 默认插入尺寸：取插入位置相邻的原页（N=0 取第 1 页，否则取第 N 页） */
    fun defaultInsertSize(pageSizes: List<PageSizePtChoice>, insertAfterPage: Int): PageSizePtChoice {
        if (pageSizes.isEmpty()) return PageSizePtChoice(595.28f, 841.89f)
        val idx = (insertAfterPage - 1).coerceIn(0, pageSizes.size - 1)
        return pageSizes[idx]
    }

    /** 原 PDF 是否各页尺寸不一致（用于提示） */
    fun hasMixedSizes(pageSizes: List<PageSizePtChoice>, tolerancePt: Float = 1f): Boolean {
        if (pageSizes.size <= 1) return false
        val first = pageSizes.first()
        return pageSizes.any {
            kotlin.math.abs(it.widthPt - first.widthPt) > tolerancePt ||
                kotlin.math.abs(it.heightPt - first.heightPt) > tolerancePt
        }
    }

    /** 尺寸载体（避免 UI 层依赖模型内部类） */
    data class PageSizePtChoice(val widthPt: Float, val heightPt: Float)
}