package com.angler.pdftool.core.pdf

import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.core.settings.SettingsStore
import com.tom_roush.pdfbox.multipdf.LayerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.util.Matrix
import java.io.File
import kotlin.math.min

/** 尺寸基准 */
enum class SizeBase { KEEP, MIN, MAX }

/** 水平对齐 */
enum class HAlign { LEFT, CENTER, RIGHT }

/** 垂直对齐 */
enum class VAlign { TOP, CENTER, BOTTOM }

/** 缩放方式 */
enum class ScaleMode { FIT, STRETCH }

/**
 * 尺寸统一策略（设计文档 4.3 分三层）。
 */
data class SizeStrategy(
    val base: SizeBase = SizeBase.KEEP,
    val hAlign: HAlign = HAlign.CENTER,
    val vAlign: VAlign = VAlign.CENTER,
    val scale: ScaleMode = ScaleMode.FIT,
) {
    val isUnify: Boolean get() = base != SizeBase.KEEP
}

/** 页面引用：来自某个源 PDF 的第 N 页（0-based） */
data class PageRef(
    val source: File,
    val pageIndex: Int,
    val sourceName: String = source.name,
)

data class MergeResult(
    val ok: Boolean,
    val pageCount: Int,
    val outputBytes: Long,
    val inputBytes: Long,
    val message: String? = null,
)

/**
 * 页面合并核心（设计文档 4.4 / 4.5.12）。
 *
 * ⚠️ 关键：必须用 `LayerUtility.importPageAsForm` + **立即 drawForm**，
 * 而不是 `importPage`。真机实测（v3.7）证明：`importPage` 对大图片流是懒引用，
 * 源文档一关就静默丢内容，页数却仍然正确。
 *
 * 用 importPageAsForm 时源文档可以在处理完该文件后立即关闭，内存最省。
 */
class PageMerger(private val fileAccess: FileAccess) {

    /**
     * @param pages        按目标顺序排列的页
     * @param strategy     尺寸策略
     * @param output       输出文件
     * @param resumeFrom   续传：已完成的 partial.pdf（null = 从头开始）
     * @param startIndex   续传：从 pages 的第几项继续
     * @param onCheckpoint 每完成一段连续同源页后回调 (outDoc, 已导入页数, 下一项下标)；
     *                     用于保存检查点。单文件超大时也会按页数兜底触发。
     * @param onProgress   0.0–1.0
     */
    fun merge(
        pages: List<PageRef>,
        strategy: SizeStrategy,
        output: File,
        resumeFrom: File? = null,
        startIndex: Int = 0,
        onCheckpoint: ((PDDocument, Int, Int) -> Unit)? = null,
        onProgress: (Float) -> Unit = {},
    ): MergeResult {
        if (pages.isEmpty()) {
            return MergeResult(false, 0, 0, 0, "没有可导出的页")
        }
        val safeStart = startIndex.coerceIn(0, pages.size)

        val totalInput = pages.map { it.source }.distinct().sumOf { it.length() }

        // 第一遍：读取所有页尺寸（PDFBox 懒解析，这一步很便宜）
        val pageSizes = readPageSizes(pages)
        val targetSize = computeTargetSize(pageSizes, strategy)

        val mem = MemoryProfile.pick(
            totalBytes = totalInput,
            scratchDir = fileAccess.scratchDir,
            mode = SettingsStore.memoryMode,
            scratchLimit = SettingsStore.scratchLimit,
        )

        // 续传时直接加载 partial.pdf 继续往里加页
        val out = if (resumeFrom != null && resumeFrom.exists() && resumeFrom.length() > 0) {
            runCatching { PDDocument.load(resumeFrom, mem) }.getOrElse { PDDocument(mem) }
        } else {
            PDDocument(mem)
        }

        try {
            val layerUtil = LayerUtility(out)
            // 续传时 out 里已经有 partial 的页
            var done = out.numberOfPages

            // 顺序遍历，按「连续同源」切成段：段末保存一次检查点。
            // 段内若累计 ≥50 页也兜底保存一次（超大单文件场景）。
            var i = safeStart
            var pagesSinceCheckpoint = 0
            while (i < pages.size) {
                val source = pages[i].source
                val segStart = i
                var j = i
                while (j < pages.size && pages[j].source == source) j++
                val segEnd = j

                PDDocument.load(source).use { src ->
                    for (k in segStart until segEnd) {
                        val ref = pages[k]
                        val srcPage = src.getPage(ref.pageIndex)
                        addPageFrom(layerUtil, out, src, srcPage, targetSize, strategy)
                        done++
                        pagesSinceCheckpoint++
                        onProgress(done.toFloat() / pages.size)

                        if (onCheckpoint != null && pagesSinceCheckpoint >= 50 && (k + 1) < pages.size) {
                            onCheckpoint.invoke(out, done, k + 1)
                            pagesSinceCheckpoint = 0
                        }
                    }
                }

                i = segEnd
                // 段末保存；最后一段不必再存（马上要整体 save）
                if (onCheckpoint != null && pagesSinceCheckpoint > 0 && i < pages.size) {
                    onCheckpoint.invoke(out, done, i)
                    pagesSinceCheckpoint = 0
                }
            }

            output.parentFile?.mkdirs()
            out.save(output)

            // ---- 完整性校验：不能只查页数，必须查体积 ----
            val pagesInOutput = PDDocument.load(output).use { it.numberOfPages }
            val outBytes = output.length()

            return when {
                pagesInOutput != pages.size ->
                    MergeResult(false, pagesInOutput, outBytes, totalInput,
                        "页数不符：期望 ${pages.size}，实际 $pagesInOutput")

                totalInput > 50 * 1024 && outBytes < totalInput * 7 / 10 ->
                    MergeResult(false, pagesInOutput, outBytes, totalInput,
                        "输出体积异常偏小（${outBytes / 1024} KB / 源 ${totalInput / 1024} KB），可能丢内容")

                else ->
                    MergeResult(true, pagesInOutput, outBytes, totalInput)
            }
        } catch (e: Throwable) {
            return MergeResult(false, 0, 0, totalInput, e.message ?: e.javaClass.simpleName)
        } finally {
            runCatching { out.close() }
        }
    }

    // ---------------------------------------------------------------- 内部

    /** 按原顺序读取每一页的 (宽, 高)。PDFBox 懒解析，这一步不会把内容读进内存。 */
    private fun readPageSizes(pages: List<PageRef>): List<PDRectangle> {
        val cache = mutableMapOf<File, PDDocument>()
        return try {
            pages.map { ref ->
                val doc = cache.getOrPut(ref.source) { PDDocument.load(ref.source) }
                val box = doc.getPage(ref.pageIndex).cropBox ?: PDRectangle.A4
                // 旋转 90/270 时，视觉宽高互换
                val rot = ((doc.getPage(ref.pageIndex).rotation % 360) + 360) % 360
                if (rot == 90 || rot == 270) PDRectangle(box.height, box.width)
                else PDRectangle(box.width, box.height)
            }
        } finally {
            cache.values.forEach { runCatching { it.close() } }
        }
    }

    private data class TargetSize(val width: Float, val height: Float)

    private fun computeTargetSize(sizes: List<PDRectangle>, strategy: SizeStrategy): TargetSize? {
        if (strategy.base == SizeBase.KEEP) return null
        val widths = sizes.map { it.width }
        val heights = sizes.map { it.height }
        return when (strategy.base) {
            SizeBase.MIN -> TargetSize(widths.min(), heights.min())
            SizeBase.MAX -> TargetSize(widths.max(), heights.max())
            SizeBase.KEEP -> null
        }
    }

    private fun addPageFrom(
        layerUtil: LayerUtility,
        out: PDDocument,
        src: PDDocument,
        srcPage: PDPage,
        target: TargetSize?,
        strategy: SizeStrategy,
    ) {
        val box = srcPage.cropBox ?: PDRectangle.A4
        val sw = box.width
        val sh = box.height

        val form = layerUtil.importPageAsForm(src, srcPage)   // 内容复制为 Form XObject

        val (tw, th) = target ?: TargetSize(sw, sh)
        val newPage = PDPage(PDRectangle(tw, th))
        out.addPage(newPage)

        val sx: Float
        val sy: Float
        when (strategy.scale) {
            ScaleMode.STRETCH -> {
                sx = tw / sw
                sy = th / sh
            }
            ScaleMode.FIT -> {
                val r = min(tw / sw, th / sh)
                sx = r
                sy = r
            }
        }
        val dw = sw * sx
        val dh = sh * sy
        val dx = when (strategy.hAlign) {
            HAlign.LEFT -> 0f
            HAlign.CENTER -> (tw - dw) / 2f
            HAlign.RIGHT -> tw - dw
        }
        val dy = when (strategy.vAlign) {
            VAlign.BOTTOM -> 0f
            VAlign.CENTER -> (th - dh) / 2f
            VAlign.TOP -> th - dh
        }

        PDPageContentStream(out, newPage).use { cs ->
            cs.saveGraphicsState()
            // PDFBox 的 cm 是 CTM 左乘：先 translate 再 scale ⇒ 点先缩放后平移
            cs.transform(Matrix.getTranslateInstance(dx, dy))
            cs.transform(Matrix.getScaleInstance(sx, sy))
            cs.drawForm(form)
            cs.restoreGraphicsState()
        }
    }
}