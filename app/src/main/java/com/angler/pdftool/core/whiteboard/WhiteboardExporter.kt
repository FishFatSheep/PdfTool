package com.angler.pdftool.core.whiteboard

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.angler.pdftool.core.font.FontProvider
import com.angler.pdftool.core.image.ImageDecoder
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.util.Matrix
import java.io.File
import kotlin.math.max

/**
 * 白板导出 PDF。
 *
 * ## 关键点
 * 1. 每页用各自的 PDRectangle
 * 2. 字体走 FontProvider 缓存（否则每个文字框嵌一份字体）
 * 3. **富文本**：逐字符取样式，按相同样式分组输出
 * 4. 斜体用文字矩阵 shear（CJK 同样有效）
 * 5. 内置字体缺字 → 系统字体轮廓转 PDF 路径
 */
object WhiteboardExporter {

    private const val TAG = "WbExporter"

    /** 斜体倾斜系数（tan 12°） */
    private const val ITALIC_SHEAR = 0.21f

    private const val LINE_HEIGHT = 1.4f

    data class Result(val ok: Boolean, val message: String? = null, val pageCount: Int = 0)

    fun export(
        context: Context,
        document: WhiteboardDocument,
        output: File,
        memory: MemoryUsageSetting,
    ): Result {
        val pages = document.pages
        if (pages.isEmpty()) return Result(false, "没有页面")

        // 模式 B：需要把原 PDF 页原样导入
        val insertSource = document.source as? DocSource.InsertInto

        return try {
            var src: PDDocument? = null
            PDDocument().use { doc ->
                val session = FontProvider.Session(context)
                try {
                    if (insertSource != null) {
                        src = runCatching { PDDocument.load(insertSource.sourceFile) }.getOrNull()
                        if (src == null) return Result(false, "原 PDF 无法打开（可能已加密或损坏），请重新选择")
                    }
                    for (page in pages) {
                        when (page.kind) {
                            PageKind.ORIGINAL -> {
                                // 原样导入：保留原文/矢量质量（importPage 会克隆内容）
                                val s = src
                                val idx = page.sourcePageIndex
                                if (s != null && idx in 0 until s.numberOfPages) {
                                    doc.importPage(s.getPage(idx))
                                }
                            }

                            PageKind.BLANK -> {
                                val pdPage = PDPage(PDRectangle(page.widthPt, page.heightPt))
                                doc.addPage(pdPage)
                                PDPageContentStream(doc, pdPage).use { cs ->
                                    drawImages(context, doc, cs, page)
                                    drawTexts(context, doc, cs, session, page)
                                }
                            }
                        }
                    }
                    output.parentFile?.mkdirs()
                    doc.save(output)
                } finally {
                    session.close()
                    runCatching { src?.close() }
                }
            }

            val outPages = PDDocument.load(output).use { it.numberOfPages }
            if (outPages != pages.size) {
                return Result(false, "页数异常：期望 ${pages.size}，实际 $outPages")
            }
            Result(true, pageCount = outPages)
        } catch (e: Throwable) {
            Log.w(TAG, "导出失败: ${e.message}")
            Result(false, e.message ?: e.javaClass.simpleName)
        }
    }

    // ================================================================ 图片

    private fun drawImages(context: Context, doc: PDDocument, cs: PDPageContentStream, page: WbPage) {
        for (img in page.images) {
            val bmp = runCatching {
                ImageDecoder.decode(img.source, maxEdgePx = 2048, applyExif = true).bitmap
            }.getOrNull() ?: continue
            try {
                val w = img.wNorm * page.widthPt
                val h = img.hNorm * page.heightPt
                val cx = img.cx * page.widthPt
                val cy = page.heightPt * (1f - img.cy)
                val pdImg: PDImageXObject = LosslessFactory.createFromImage(doc, bmp)
                cs.saveGraphicsState()
                if (img.rotationDeg != 0f) cs.transform(rotationAbout(cx, cy, -img.rotationDeg))
                cs.drawImage(pdImg, cx - w / 2f, cy - h / 2f, w, h)
                cs.restoreGraphicsState()
            } catch (e: Throwable) {
                Log.w(TAG, "图片绘制失败: ${e.message}")
            } finally {
                runCatching { bmp.recycle() }
            }
        }
    }

    private fun rotationAbout(px: Float, py: Float, deg: Float): Matrix {
        val rad = Math.toRadians(deg.toDouble())
        val cos = Math.cos(rad).toFloat()
        val sin = Math.sin(rad).toFloat()
        return Matrix(cos, sin, -sin, cos, px - px * cos + py * sin, py - px * sin - py * cos)
    }

    // ================================================================ 文字（富文本）

    private fun drawTexts(
        context: Context,
        doc: PDDocument,
        cs: PDPageContentStream,
        session: FontProvider.Session,
        page: WbPage,
    ) {
        for (box in page.texts) {
            if (box.text.isEmpty()) continue
            val runs = box.normalizedRuns()
            val text = box.text
            val n = text.length

            // 每个字符的字体与宽度（按 1.0 缩放先算）
            val fonts = arrayOfNulls<PDFont>(n)
            val styles = arrayOfNulls<RunStyle>(n)
            val widths = FloatArray(n)
            for (i in 0 until n) {
                val st = styleAt(runs, i)
                val font = session.font(doc, st.family, st.weight)
                fonts[i] = font
                styles[i] = st
                widths[i] = charWidth(context, font, st.sizePt, text[i])
            }

            // 换行（按宽度）
            val lines = wrap(context, box, runs, widths)

            fun paraStart(line: IntRange) =
                line.isEmpty() || line.first == 0 || text[line.first - 1] == '\n'

            fun paraEnd(line: IntRange) =
                line.isEmpty() || line.last + 1 >= text.length || text[line.last + 1] == '\n'

            // 每个字符属于第几段（用于逐段取排版样式）
            val paraOfChar = IntArray(text.length)
            run {
                var idx = 0
                for (i in text.indices) {
                    if (text[i] == '\n') { paraOfChar[i] = idx; idx++ }
                    else paraOfChar[i] = idx
                }
            }

            fun styleOfLine(line: IntRange): ParaStyle {
                val i = if (line.isEmpty()) 0 else line.first.coerceIn(0, (text.length - 1).coerceAtLeast(0))
                return box.paraStyleOf(if (text.isEmpty()) 0 else paraOfChar[i])
            }

            // 溢出自动缩字（含段间距）
            var scale = 1f
            val totalH = lines.sumOf { line ->
                val ps = styleOfLine(line)
                val maxSize = if (line.isEmpty()) 14.0
                else line.maxOf { styleAt(runs, it).sizePt.toDouble() }
                var h = maxSize * ps.lineSpacing.coerceIn(0.8f, 3f)
                if (paraStart(line)) h += ps.spaceBeforePt
                if (paraEnd(line)) h += ps.spaceAfterPt
                h
            }.toFloat()
            if (totalH > box.hPt && totalH > 0f) {
                scale = (box.hPt / totalH).coerceIn(0.5f, 1f)
            }

            var top = page.heightPt - box.yPt
            for (line in lines) {
                val ps = styleOfLine(line)
                val isParaStart = paraStart(line)
                val ls = ps.lineSpacing.coerceIn(0.8f, 3f)
                if (isParaStart) top -= ps.spaceBeforePt * scale

                val maxSize = if (line.isEmpty()) 14f else line.maxOf { styleAt(runs, it).sizePt }
                val lineH = maxSize * ls * scale
                val baseline = top - maxSize * scale

                val lineW = line.sumOf { widths[it].toDouble() }.toFloat() * scale
                // 首行缩进：只对段落第一行、且左对齐时生效
                val indentPx = if (isParaStart && ps.firstLineIndentChars > 0f && !line.isEmpty() &&
                    ps.align == TextAlign.LEFT
                ) {
                    ps.firstLineIndentChars * styleAt(runs, line.first).sizePt * scale
                } else 0f

                val x0 = when (ps.align) {
                    TextAlign.LEFT -> box.xPt + indentPx
                    TextAlign.CENTER -> box.xPt + (box.wPt - lineW) / 2f
                    TextAlign.RIGHT -> box.xPt + box.wPt - lineW
                }
                drawLine(context, cs, box, text, line, styles, fonts, widths, x0, baseline, scale)
                top -= lineH
                if (paraEnd(line)) top -= ps.spaceAfterPt * scale
            }
        }
    }

    private fun styleAt(runs: List<StyleRun>, index: Int): RunStyle =
        runs.firstOrNull { index >= it.start && index < it.end }?.style ?: TextRuns.DEFAULT

    /** 换行：返回每行的字符下标范围 */
    private fun wrap(
        context: Context,
        box: TextBox,
        runs: List<StyleRun>,
        widths: FloatArray,
    ): List<IntRange> {
        val text = box.text
        val lines = ArrayList<IntRange>()
        var start = 0
        var w = 0f
        var lastSpace = -1
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '\n') {
                lines.add(start until i)
                start = i + 1
                w = 0f
                lastSpace = -1
                i++
                continue
            }
            val cw = widths[i]
            if (w + cw > box.wPt && i > start) {
                if (ch.isWhitespace() || isCjk(ch)) {
                    lines.add(start until i)
                    start = i
                    w = 0f
                    lastSpace = -1
                } else if (lastSpace >= start) {
                    lines.add(start until lastSpace)
                    start = lastSpace + 1
                    w = (start..i).sumOf { widths[it].toDouble() }.toFloat()
                    lastSpace = -1
                } else {
                    lines.add(start until i)
                    start = i
                    w = 0f
                    lastSpace = -1
                }
            }
            w += cw
            if (ch == ' ') lastSpace = i
            i++
        }
        if (start < text.length) lines.add(start until text.length)
        if (lines.isEmpty()) lines.add(start until start)
        return lines
    }

    /** 画一行：按样式分组，能渲染的输出文字，缺字的画轮廓 */
    private fun drawLine(
        context: Context,
        cs: PDPageContentStream,
        box: TextBox,
        text: String,
        line: IntRange,
        styles: Array<RunStyle?>,
        fonts: Array<PDFont?>,
        widths: FloatArray,
        startX: Float,
        baselineY: Float,
        scale: Float,
    ) {
        var x = startX
        var i = line.first
        while (i <= line.last) {
            val font = fonts[i] ?: break
            val st = styles[i] ?: TextRuns.DEFAULT
            val runStart = i
            while (i <= line.last && styles[i] == st) i++
            val runText = text.substring(runStart, i)

            var j = 0
            while (j < runText.length) {
                val ch = runText[j]
                if (FontProvider.canRender(font, ch)) {
                    val sb = StringBuilder()
                    while (j < runText.length && FontProvider.canRender(font, runText[j])) {
                        sb.append(runText[j]); j++
                    }
                    val piece = sb.toString()
                    drawRun(cs, font, st, box.italic, piece, x, baselineY, st.sizePt * scale)
                    x += runWidth(font, piece, st.sizePt * scale)
                } else {
                    val advance = FontProvider
                        .glyphWidth(context, st.family, st.weight, ch) / 1000f * st.sizePt * scale
                    drawGlyphOutline(context, cs, st, box.italic, ch, x, baselineY, st.sizePt * scale)
                    x += advance
                    j++
                }
            }
        }
    }

    private fun drawRun(
        cs: PDPageContentStream,
        font: PDFont,
        style: RunStyle,
        italic: Boolean,
        text: String,
        x: Float,
        baselineY: Float,
        size: Float,
    ) {
        cs.beginText()
        cs.setFont(font, size)
        cs.setNonStrokingColor(
            (style.colorArgb shr 16) and 0xFF,
            (style.colorArgb shr 8) and 0xFF,
            style.colorArgb and 0xFF,
        )
        val m = if (italic) Matrix(1f, 0f, ITALIC_SHEAR, 1f, x, baselineY)
        else Matrix.getTranslateInstance(x, baselineY)
        cs.setTextMatrix(m)
        cs.showText(text)
        cs.endText()
    }

    private fun drawGlyphOutline(
        context: Context,
        cs: PDPageContentStream,
        style: RunStyle,
        italic: Boolean,
        ch: Char,
        x: Float,
        baselineY: Float,
        size: Float,
    ) {
        if (ch.isWhitespace()) return
        val path = FontProvider.glyphPath(context, style.family, style.weight, ch) ?: return
        val scale = size / 1000f
        val approx = runCatching { path.approximate(0.4f) }.getOrNull() ?: return
        if (approx.size < 4) return

        cs.saveGraphicsState()
        try {
            cs.setNonStrokingColor(
                (style.colorArgb shr 16) and 0xFF,
                (style.colorArgb shr 8) and 0xFF,
                style.colorArgb and 0xFF,
            )
            var i = 1
            var prevFrac = -1f
            while (i + 2 < approx.size) {
                val frac = approx[i]
                val px = approx[i + 1]
                val py = approx[i + 2]
                val shear = if (italic) -py * ITALIC_SHEAR else 0f
                val xPdf = x + (px + shear) * scale
                val yPdf = baselineY - py * scale
                if (prevFrac < 0f || frac < prevFrac - 1e-4f) cs.moveTo(xPdf, yPdf)
                else cs.lineTo(xPdf, yPdf)
                prevFrac = frac
                i += 3
            }
            cs.fill()
        } finally {
            cs.restoreGraphicsState()
        }
    }

    // ================================================================ 度量

    private fun charWidth(context: Context, font: PDFont, size: Float, ch: Char): Float {
        if (FontProvider.canRender(font, ch)) return runWidth(font, ch.toString(), size)
        return FontProvider.glyphWidth(context, font.familyHint(), 400, ch) / 1000f * size
    }

    /** 缺字时用系统字体量宽（family 由调用处的样式决定，这里退化为 sans） */
    private fun PDFont.familyHint(): FontProvider.Family = FontProvider.Family.SANS

    private fun runWidth(font: PDFont, text: String, size: Float): Float =
        runCatching { font.getStringWidth(text) / 1000f * size }.getOrDefault(0f)

    private fun isCjk(ch: Char): Boolean =
        ch.code in 0x4E00..0x9FFF || ch.code in 0x3000..0x303F || ch.code in 0xFF00..0xFFEF
}