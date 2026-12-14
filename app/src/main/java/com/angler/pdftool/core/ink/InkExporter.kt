package com.angler.pdftool.core.ink

import android.graphics.Bitmap
import android.util.Log
import com.angler.pdftool.core.image.ImageDecoder
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import com.tom_roush.pdfbox.util.Matrix
import java.io.File
import kotlin.math.max

/**
 * 把涂鸦和贴图写进 PDF。
 *
 * ## 坐标系统（最容易出 bug 的地方）
 *
 * ```
 * 画布（显示空间）         PDF（页面空间）
 *   原点左上，y 向下          原点左下，y 向上
 *   尺寸 DW × DH             尺寸 W × H（未旋转）
 * ```
 *
 * 屏幕上的点都存成**归一化坐标**（0..1，相对显示区域左上角）。
 * 导出时：
 * 1. 先把归一化坐标转成「显示空间、y 向上」的点：
 *    `dx = nx * DW`，`dy = DH * (1 - ny)`
 * 2. 再用一个矩阵把显示空间映射回页面空间（同时处理 /Rotate 旋转和 CropBox 偏移）
 *
 * 旋转矩阵推导（页面顺时针旋转 R 度后显示）：
 *
 * | /Rotate | 显示尺寸 | 显示(left-bottom) → 页面 |
 * |---|---|---|
 * | 0   | (W, H) | (dx, dy) → (dx, dy) |
 * | 90  | (H, W) | (dx, dy) → (W - dy, dx) |
 * | 180 | (W, H) | (dx, dy) → (W - dx, H - dy) |
 * | 270 | (H, W) | (dx, dy) → (dy, H - dx) |
 */
object InkExporter {

    private const val TAG = "InkExporter"

    data class Result(
        val ok: Boolean,
        val editedPages: Int = 0,
        val message: String? = null,
    )

    /**
     * @param source   原 PDF
     * @param pages    页号 → 该页标注
     * @param output   输出文件
     */
    fun export(
        source: File,
        pages: Map<Int, PageInk>,
        output: File,
        memory: MemoryUsageSetting,
    ): Result {
        val edited = pages.filterValues { !it.isEmpty }
        if (edited.isEmpty()) return Result(false, 0, "没有需要导出的标注")

        return try {
            PDDocument.load(source, memory).use { doc ->
                for ((pageIndex, ink) in edited) {
                    if (pageIndex < 0 || pageIndex >= doc.numberOfPages) continue
                    val page = doc.getPage(pageIndex)

                    // 图片只解码一次，本页用完即回收
                    val decoded = mutableMapOf<Sticker, Bitmap?>()

                    PDPageContentStream(
                        doc, page,
                        PDPageContentStream.AppendMode.APPEND,
                        true,   // compress
                        true,   // resetContext
                    ).use { cs ->
                        cs.saveGraphicsState()
                        cs.transform(displayToPageMatrix(page))

                        val dw = displayWidth(page)
                        val dh = displayHeight(page)

                        for (stroke in ink.strokes) drawStroke(cs, doc, page, stroke, dw, dh)
                        for (sticker in ink.stickers) drawSticker(cs, doc, sticker, dw, dh, decoded)

                        cs.restoreGraphicsState()
                    }

                    decoded.values.forEach { bmp -> runCatching { bmp?.recycle() } }
                }

                output.parentFile?.mkdirs()
                doc.save(output)
            }

            // 校验：输出能打开，页数与原文件一致
            val outPages = PDDocument.load(output).use { it.numberOfPages }
            val srcPages = PDDocument.load(source).use { it.numberOfPages }
            if (outPages != srcPages) {
                return Result(false, edited.size, "页数异常：源 $srcPages 页，输出 $outPages 页")
            }
            Result(true, edited.size)
        } catch (e: Throwable) {
            Log.w(TAG, "导出失败: ${e.message}")
            Result(false, 0, e.message ?: e.javaClass.simpleName)
        }
    }

    // ================================================================ 坐标

    private fun normRotation(page: PDPage): Int =
        ((page.rotation % 360) + 360) % 360

    private fun box(page: PDPage): PDRectangle = page.cropBox ?: PDRectangle.A4

    /** 显示宽度（已考虑旋转） */
    fun displayWidth(page: PDPage): Float {
        val b = box(page)
        return if (normRotation(page) == 90 || normRotation(page) == 270) b.height else b.width
    }

    /** 显示高度（已考虑旋转） */
    fun displayHeight(page: PDPage): Float {
        val b = box(page)
        return if (normRotation(page) == 90 || normRotation(page) == 270) b.width else b.height
    }

    /**
     * 显示空间（y 向上，原点在显示区左下）→ 页面空间的变换矩阵。
     * 同时处理 CropBox 的 lowerLeft 偏移。
     */
    internal fun displayToPageMatrix(page: PDPage): Matrix {
        val b = box(page)
        val w = b.width
        val h = b.height
        val llx = b.lowerLeftX
        val lly = b.lowerLeftY
        return when (normRotation(page)) {
            90 -> Matrix(0f, 1f, -1f, 0f, w + llx, lly)
            180 -> Matrix(-1f, 0f, 0f, -1f, w + llx, h + lly)
            270 -> Matrix(0f, -1f, 1f, 0f, llx, h + lly)
            else -> Matrix(1f, 0f, 0f, 1f, llx, lly)
        }
    }

    /** 归一化点 → 显示空间点（y 向上） */
    internal fun toDisplay(p: NormPoint, dw: Float, dh: Float): Pair<Float, Float> =
        (p.x * dw) to (dh * (1f - p.y))

    // ================================================================ 绘制

    private fun drawStroke(
        cs: PDPageContentStream,
        doc: PDDocument,
        page: PDPage,
        s: InkStroke,
        dw: Float,
        dh: Float,
    ) {
        if (s.points.isEmpty()) return
        cs.saveGraphicsState()
        try {
            val a = (s.colorArgb ushr 24) and 0xFF
            val r = (s.colorArgb shr 16) and 0xFF
            val g = (s.colorArgb shr 8) and 0xFF
            val b = s.colorArgb and 0xFF
            cs.setStrokingColor(r, g, b)
            cs.setLineWidth(max(s.widthNorm * dw, 0.4f))
            cs.setLineCapStyle(1)    // round
            cs.setLineJoinStyle(1)   // round

            val alpha = s.alpha * (a / 255f)
            if (alpha < 0.999f) {
                val gs = PDExtendedGraphicsState().apply {
                    setStrokingAlphaConstant(alpha)
                    setNonStrokingAlphaConstant(alpha)
                }
                val name = page.resources.add(gs)
                cs.setGraphicsStateParameters(gs)
            }

            val first = toDisplay(s.points[0], dw, dh)
            cs.moveTo(first.first, first.second)
            for (i in 1 until s.points.size) {
                val pt = toDisplay(s.points[i], dw, dh)
                cs.lineTo(pt.first, pt.second)
            }
            // 单点（点击一下）：画一个极短线段，配合圆头会得到一个圆点
            if (s.points.size == 1) {
                cs.lineTo(first.first + 0.01f, first.second)
            }
            cs.stroke()
        } finally {
            cs.restoreGraphicsState()
        }
    }

    /**
     * 绕点 (px, py) 旋转 deg 度的矩阵，显式写出 e/f，避免依赖
     * `Matrix.getRotateInstance(θ, x, y)` 的旋转中心语义。
     *
     * 映射：(x, y) → (cos·x − sin·y + e, sin·x + cos·y + f)
     */
    internal fun rotationAbout(px: Float, py: Float, deg: Float): Matrix {
        val rad = Math.toRadians(deg.toDouble())
        val cos = Math.cos(rad).toFloat()
        val sin = Math.sin(rad).toFloat()
        val e = px - px * cos + py * sin
        val f = py - px * sin - py * cos
        return Matrix(cos, sin, -sin, cos, e, f)
    }

    private fun drawSticker(
        cs: PDPageContentStream,
        doc: PDDocument,
        sticker: Sticker,
        dw: Float,
        dh: Float,
        cache: MutableMap<Sticker, Bitmap?>,
    ) {
        val bmp = cache.getOrPut(sticker) {
            ImageDecoder.decode(sticker.file, maxEdgePx = 2480).bitmap
        } ?: return

        val w = sticker.wNorm * dw
        val h = sticker.hNorm * dh
        val cx = sticker.cx * dw
        val cy = dh * (1f - sticker.cy)
        val x = cx - w / 2f
        val y = cy - h / 2f

        cs.saveGraphicsState()
        try {
            val img = LosslessFactory.createFromImage(doc, bmp)
            // 贴图自身旋转：屏幕顺时针为正，PDF 的 y 向上，故取负角
            if (sticker.rotationDeg != 0f) {
                cs.transform(rotationAbout(cx, cy, -sticker.rotationDeg))
            }
            cs.drawImage(img, x, y, w, h)
        } finally {
            cs.restoreGraphicsState()
        }
    }
}