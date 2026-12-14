package com.angler.pdftool.core.watermark

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.angler.pdftool.core.font.FontProvider
import com.angler.pdftool.core.image.ImageDecoder
import com.angler.pdftool.core.ink.InkExporter
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.util.Matrix
import java.io.File

/**
 * 水印：在 PDF 页面上叠加文字或图片水印。
 *
 * ## 坐标
 * 在「显示空间」里算好位置（页面按 /Rotate 旋转后的宽高，y 向上），
 * 再乘 [InkExporter.displayToPageMatrix] 映射回页面空间 —— 旋转页也能正着显示。
 *
 * ## 透明度
 * 必须用 ExtGState 的 `nonStrokingAlphaConstant`（`setNonStrokingColor` 的 alpha 无效）。
 *
 * ## 平铺
 * 按配置间距整页重复；单个模式只在归一化中心点画一次。
 */
object WatermarkEngine {

    private const val TAG = "WatermarkEngine"

    data class Result(
        val ok: Boolean,
        val pagesTouched: Int = 0,
        val message: String? = null,
    )

    fun apply(
        context: Context,
        source: File,
        output: File,
        config: WatermarkConfig,
        memory: MemoryUsageSetting,
        /** 源 PDF 的打开密码（批量/加密源用） */
        password: String? = null,
    ): Result {
        val cfg = config.normalized()
        if (cfg.kind == WatermarkKind.TEXT && cfg.text.isBlank()) {
            return Result(false, message = "水印文字不能为空")
        }
        if (cfg.kind == WatermarkKind.IMAGE && (cfg.imageFile == null || !cfg.imageFile.exists())) {
            return Result(false, message = "请先选择水印图片")
        }

        var bitmap: Bitmap? = null
        return try {
            PDDocument.load(source, password ?: "", memory).use { doc ->
                // 带密码打开的文件仍保留加密字典，保存前必须移除（输出为无水印副本）
                if (doc.isEncrypted) doc.isAllSecurityToBeRemoved = true
                val targets = cfg.selection.resolve(doc.numberOfPages)
                if (targets.isEmpty()) return Result(false, message = "没有可处理的页面")

                val session = FontProvider.Session(context)
                try {
                    val font = if (cfg.kind == WatermarkKind.TEXT) {
                        session.font(doc, cfg.family, cfg.weight)
                    } else null

                    val image: PDImageXObject? = if (cfg.kind == WatermarkKind.IMAGE) {
                        val d = ImageDecoder.decode(cfg.imageFile!!, maxEdgePx = 1400)
                        bitmap = d.bitmap ?: return Result(false, message = d.error ?: "图片解码失败")
                        LosslessFactory.createFromImage(doc, d.bitmap!!)
                    } else null

                    var touched = 0
                    for (index in targets) {
                        if (index < 0 || index >= doc.numberOfPages) continue
                        val page = doc.getPage(index)
                        PDPageContentStream(
                            doc, page,
                            PDPageContentStream.AppendMode.APPEND,
                            true,
                            true,
                        ).use { cs ->
                            drawPage(cs, page, cfg, font, image)
                        }
                        touched++
                    }

                    output.parentFile?.mkdirs()
                    doc.save(output)
                    return verify(source, output, touched, cfg, password)
                } finally {
                    session.close()
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "水印失败: ${e.message}", e)
            Result(false, message = e.message ?: e.javaClass.simpleName)
        } finally {
            runCatching { bitmap?.recycle() }
        }
    }

    // ---------------------------------------------------------------- 绘制

    private fun drawPage(
        cs: PDPageContentStream,
        page: PDPage,
        cfg: WatermarkConfig,
        font: com.tom_roush.pdfbox.pdmodel.font.PDFont?,
        image: PDImageXObject?,
    ) {
        val (dw, dh) = displaySize(page)

        cs.saveGraphicsState()
        try {
            cs.transform(InkExporter.displayToPageMatrix(page))

            val gs = PDExtendedGraphicsState().apply {
                nonStrokingAlphaConstant = cfg.alpha
                strokingAlphaConstant = cfg.alpha
            }
            cs.setGraphicsStateParameters(gs)

            if (cfg.layout == WatermarkLayout.SINGLE) {
                val cx = cfg.centerXNorm * dw
                val cy = cfg.centerYNorm * dh
                drawOne(cs, cfg, font, image, cx, cy, dw, dh)
            } else {
                val stepY = cfg.vGapPt
                val stepX = cfg.hGapPt
                // 从负半格开始，保证四边都被覆盖
                var y = cfg.vOffsetPt - stepY
                while (y < dh + stepY) {
                    var x = cfg.hOffsetPt - stepX
                    while (x < dw + stepX) {
                        drawOne(cs, cfg, font, image, x, y, dw, dh)
                        x += stepX
                    }
                    y += stepY
                }
            }
        } finally {
            cs.restoreGraphicsState()
        }
    }


    private fun drawOne(
        cs: PDPageContentStream,
        cfg: WatermarkConfig,
        font: com.tom_roush.pdfbox.pdmodel.font.PDFont?,
        image: PDImageXObject?,
        cx: Float,
        cy: Float,
        dw: Float,
        dh: Float,
    ) {
        cs.saveGraphicsState()
        try {
            cs.transform(Matrix.getRotateInstance(Math.toRadians(cfg.rotationDeg.toDouble()), cx, cy))

            when (cfg.kind) {
                WatermarkKind.TEXT -> {
                    val f = font ?: return
                    // 水印大小 = 占页高 % → 字号 pt（按当前页高度换算）
                    val sizePt = cfg.textSizePt(dh)
                    cs.beginText()
                    cs.setFont(f, sizePt)
                    val (r, g, b) = argb(cfg.colorArgb)
                    cs.setNonStrokingColor(r, g, b)
                    val tw = FontProvider.textWidth(f, cfg.text, sizePt)
                    val tx = cx - tw / 2f
                    val ty = cy - sizePt * 0.36f
                    cs.newLineAtOffset(tx, ty)
                    cs.showText(cfg.text)
                    cs.endText()
                }

                WatermarkKind.IMAGE -> {
                    val img = image ?: return
                    // 水印大小 = 占页宽 % → 图片宽度 pt（按当前页宽度换算）
                    val iw = cfg.imageWidthPt(dw)
                    val ih = iw * img.height.toFloat() / img.width.toFloat()
                    cs.drawImage(img, cx - iw / 2f, cy - ih / 2f, iw, ih)
                }
            }
        } finally {
            cs.restoreGraphicsState()
        }
    }

    private fun argb(c: Int): Triple<Float, Float, Float> {
        val r = ((c shr 16) and 0xFF) / 255f
        val g = ((c shr 8) and 0xFF) / 255f
        val b = (c and 0xFF) / 255f
        return Triple(r, g, b)
    }

    // ---------------------------------------------------------------- 尺寸

    private fun box(page: PDPage): PDRectangle = page.cropBox ?: PDRectangle.A4

    private fun normRotation(page: PDPage): Int = ((page.rotation % 360) + 360) % 360

    /** 显示空间宽高（考虑 /Rotate） */
    private fun displaySize(page: PDPage): Pair<Float, Float> {
        val b = box(page)
        return when (normRotation(page)) {
            90, 270 -> b.height to b.width
            else -> b.width to b.height
        }
    }

    // ---------------------------------------------------------------- 校验

    private fun verify(
        source: File,
        output: File,
        touched: Int,
        cfg: WatermarkConfig,
        password: String? = null,
    ): Result {
        val srcPages = PDDocument.load(source, password ?: "").use { it.numberOfPages }
        val outPages = PDDocument.load(output).use { it.numberOfPages }
        if (outPages != srcPages) {
            return Result(false, touched, "页数异常：源 $srcPages 页，输出 $outPages 页")
        }
        if (cfg.kind == WatermarkKind.TEXT) {
            val text = PDDocument.load(output).use { PDFTextStripper().getText(it) }
                .replace(Regex("\\s+"), "")
            val expect = cfg.text.replace(Regex("\\s+"), "")
            if (!text.contains(expect)) {
                return Result(false, touched, "水印文字未能读回，已放弃")
            }
        }
        return Result(true, touched)
    }
}