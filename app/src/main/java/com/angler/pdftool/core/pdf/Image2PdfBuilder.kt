package com.angler.pdftool.core.pdf

import android.graphics.Bitmap
import com.angler.pdftool.core.image.ImageDecoder
import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.core.settings.SettingsStore
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import java.io.File
import kotlin.math.min

/** 图片 → PDF 的页面尺寸策略 */
enum class ImagePageSize {
    /** 按图片原始像素（1px = 1pt），不留白 */
    NATIVE,
    /** 统一 A4 竖版，等比缩放居中 */
    A4_PORTRAIT,
    /** 统一 A4 横版 */
    A4_LANDSCAPE,
    /**
     * 统一宽度竖排（不留白）：所有页等宽，高度按各自比例。
     * 宽度取所有图片中最大的宽度。横图会产生短横向页（不裁切）。
     */
    UNIFORM_WIDTH,
    /**
     * 统一高度（不留白）：所有页等高，宽度按各自比例。
     * 高度取所有图片中最大的高度。
     */
    UNIFORM_HEIGHT,
}

data class Image2PdfResult(
    val ok: Boolean,
    val pageCount: Int,
    val outputBytes: Long,
    val failed: List<String> = emptyList(),
    val message: String? = null,
)

/**
 * 图片合成 PDF（设计文档 6）。
 *
 * 内存控制：逐张解码 → 绘制 → 立即 recycle，不把多张图同时驻留。
 */
class Image2PdfBuilder(private val fileAccess: FileAccess) {

    fun build(
        images: List<File>,
        sizeMode: ImagePageSize,
        output: File,
        onProgress: (Float) -> Unit = {},
    ): Image2PdfResult {
        if (images.isEmpty()) return Image2PdfResult(false, 0, 0, message = "没有图片")

        val totalBytes = images.sumOf { it.length() }
        val mem = MemoryProfile.pick(
            totalBytes = totalBytes,
            scratchDir = fileAccess.scratchDir,
            mode = SettingsStore.memoryMode,
            scratchLimit = SettingsStore.scratchLimit,
        )

        val doc = PDDocument(mem)
        val failed = mutableListOf<String>()
        var built = 0

        // 「统一宽度/高度」模式需要先算出所有图中的最大宽/高作为基准
        var baseW = 0
        var baseH = 0
        if (sizeMode == ImagePageSize.UNIFORM_WIDTH || sizeMode == ImagePageSize.UNIFORM_HEIGHT) {
            for (f in images) {
                val s = ImageDecoder.probeSize(f) ?: continue
                if (s.first > baseW) baseW = s.first
                if (s.second > baseH) baseH = s.second
            }
            if (baseW <= 0 || baseH <= 0) {
                return Image2PdfResult(false, 0, 0, failed, "无法读取图片尺寸")
            }
        }

        try {
            images.forEachIndexed { index, file ->
                val decoded = ImageDecoder.decode(file, maxEdgePx = 2480)
                val bmp = decoded.bitmap
                if (bmp == null) {
                    failed += "${file.name}: ${decoded.error ?: "解码失败"}"
                    onProgress((index + 1f) / images.size)
                    return@forEachIndexed
                }

                try {
                    val (pageW, pageH) = pageSizeFor(bmp, sizeMode, baseW, baseH)
                    val page = PDPage(PDRectangle(pageW, pageH))
                    doc.addPage(page)

                    val pdImage = lossless(doc, bmp)

                    PDPageContentStream(doc, page).use { cs ->
                        if (isFullBleed(sizeMode)) {
                            // 不留白：铺满整页
                            cs.drawImage(pdImage, 0f, 0f, pageW, pageH)
                        } else {
                            // 等比缩放居中
                            val scale = min(pageW / bmp.width, pageH / bmp.height)
                            val dw = bmp.width * scale
                            val dh = bmp.height * scale
                            cs.drawImage(pdImage, (pageW - dw) / 2f, (pageH - dh) / 2f, dw, dh)
                        }
                    }
                    built++
                } catch (e: Throwable) {
                    failed += "${file.name}: ${e.message}"
                } finally {
                    bmp.recycle()
                }
                onProgress((index + 1f) / images.size)
            }

            if (built == 0) {
                return Image2PdfResult(false, 0, 0, failed, "所有图片都处理失败")
            }

            output.parentFile?.mkdirs()
            doc.save(output)

            val pages = PDDocument.load(output).use { it.numberOfPages }
            return if (pages != built) {
                Image2PdfResult(false, pages, output.length(), failed, "页数不符：期望 $built，实际 $pages")
            } else {
                Image2PdfResult(true, pages, output.length(), failed)
            }
        } catch (e: Throwable) {
            return Image2PdfResult(false, built, 0, failed, e.message ?: e.javaClass.simpleName)
        } finally {
            runCatching { doc.close() }
        }
    }

    /** 是否「铺满整页、不留白」 */
    private fun isFullBleed(mode: ImagePageSize): Boolean = when (mode) {
        ImagePageSize.NATIVE,
        ImagePageSize.UNIFORM_WIDTH,
        ImagePageSize.UNIFORM_HEIGHT -> true
        ImagePageSize.A4_PORTRAIT,
        ImagePageSize.A4_LANDSCAPE -> false
    }

    private fun pageSizeFor(
        bmp: Bitmap,
        mode: ImagePageSize,
        baseW: Int,
        baseH: Int,
    ): Pair<Float, Float> = when (mode) {
        ImagePageSize.NATIVE -> bmp.width.toFloat() to bmp.height.toFloat()
        ImagePageSize.A4_PORTRAIT -> PDRectangle.A4.width to PDRectangle.A4.height
        ImagePageSize.A4_LANDSCAPE -> PDRectangle.A4.height to PDRectangle.A4.width

        // 统一宽度：W 固定 = 最大宽，H 按图片比例
        ImagePageSize.UNIFORM_WIDTH -> {
            val w = if (baseW > 0) baseW.toFloat() else bmp.width.toFloat()
            val h = w * bmp.height / bmp.width.toFloat()
            w to h
        }

        // 统一高度：H 固定 = 最大高，W 按图片比例
        ImagePageSize.UNIFORM_HEIGHT -> {
            val h = if (baseH > 0) baseH.toFloat() else bmp.height.toFloat()
            val w = h * bmp.width / bmp.height.toFloat()
            w to h
        }
    }

    private fun lossless(doc: PDDocument, bmp: Bitmap) = LosslessFactory.createFromImage(doc, bmp)
}