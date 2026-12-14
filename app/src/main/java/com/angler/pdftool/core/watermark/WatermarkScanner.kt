package com.angler.pdftool.core.watermark

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import java.io.File

/**
 * 去水印：扫描 PDF 里可能的水印来源。
 *
 * PDF 里水印的 4 种存在形式（可去除性不同）：
 *
 * | 类型 | 说明 | 本工具 |
 * |---|---|---|
 * | ① 注释型 | `/Annots` 里的 Watermark / Stamp / FreeText 等 | ✅ 直接删注释 |
 * | ② 独立 XObject 型 | 页面资源里每页都画同一个 Form/Image | ✅ 删 `/Name Do` 绘制指令 |
 * | ③ 内联文字型 | 直接在内容流里 `Tj`/`TJ` 画的文字 | ✅ 需用户提供水印文字 |
 * | ④ 烧录型 | 已经是背景图片的一部分 | ❌ 无法去除 |
 */
object WatermarkScanner {

    /** 页面数上限保护：页数太多时只扫前 N 页，避免卡死 */
    private const val MAX_SCAN_PAGES = 300

    /** 低层候选：注释型 */
    data class AnnotationCandidate(
        val subtype: String,
        val pageCount: Int,
        val occurrences: Int,
        val sample: String,
    )

    /** 低层候选：XObject 型 */
    data class XObjectCandidate(
        val name: String,
        val kind: String,
        val pageCount: Int,
        val occurrences: Int,
    )

    /** 低层候选：内联文字型 */
    data class TextCandidate(
        val text: String,
        val pageCount: Int,
        val occurrences: Int,
        val minSize: Float,
        val maxSize: Float,
    )

    data class Result(
        val pageCount: Int,
        val annotations: List<AnnotationCandidate>,
        val xobjects: List<XObjectCandidate>,
        val texts: List<TextCandidate>,
        val scannedPages: Int,
    ) {
        val isEmpty: Boolean
            get() = annotations.isEmpty() && xobjects.isEmpty() && texts.isEmpty()
    }

    fun scan(
        file: File,
        memory: MemoryUsageSetting,
        /** 源 PDF 的打开密码（批量/加密源用） */
        password: String? = null,
    ): Result {
        PDDocument.load(file, password ?: "", memory).use { doc ->
            val pages = minOf(doc.numberOfPages, MAX_SCAN_PAGES)

            val annotCount = LinkedHashMap<String, Pair<Int, Int>>()   // key → (pages, occurrences)
            val annotSample = LinkedHashMap<String, String>()
            val xobjMap = LinkedHashMap<String, Triple<String, Int, Int>>()  // name → (kind, pages, occurrences)
            val textMap = LinkedHashMap<String, IntArray>()                  // text → [pages, occurrences]
            val textSize = LinkedHashMap<String, Pair<Float, Float>>()

            for (i in 0 until pages) {
                val page = doc.getPage(i)

                // ---------- ① 注释 ----------
                val annotSeenOnPage = HashSet<String>()
                runCatching { page.annotations }.getOrNull()?.forEach { ann ->
                    val subtype = runCatching { ann.subtype }.getOrNull() ?: "Unknown"
                    val key = subtype
                    val old = annotCount[key] ?: (0 to 0)
                    val pages = old.first + if (annotSeenOnPage.add(key)) 1 else 0
                    annotCount[key] = pages to (old.second + 1)
                    if (subtype !in annotSample) {
                        annotSample[subtype] = runCatching { ann.contents }.getOrNull().orEmpty()
                    }
                }

                // ---------- ② XObject ----------
                val res = runCatching { page.resources }.getOrNull()
                val xobjs = runCatching { res?.xObjectNames }.getOrNull() ?: emptySet()
                val drawnNames = contentTokens(page).let { tokens -> drawnXObjectNames(tokens) }
                xobjs.forEach { name ->
                    val xo = runCatching { res?.getXObject(name) }.getOrNull() ?: return@forEach
                    val kind = when {
                        xo is com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject -> "Image"
                        xo is com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject -> "Form"
                        else -> xo.javaClass.simpleName
                    }
                    val occ = drawnNames[name.name] ?: 0
                    val old = xobjMap[name.name] ?: Triple(kind, 0, 0)
                    xobjMap[name.name] = Triple(
                        kind,
                        old.second + 1,
                        old.third + occ,
                    )
                }

                // ---------- ③ 内联文字 ----------
                val textSeenOnPage = HashSet<String>()
                collectText(doc, page).forEach { occ ->
                    val key = occ.text
                    val arr = textMap.getOrPut(key) { intArrayOf(0, 0) }
                    // arr[0] = 出现的**页数**（每页只算一次），arr[1] = 出现次数
                    if (textSeenOnPage.add(key)) arr[0] += 1
                    arr[1] += 1
                    val sz = textSize[key]
                    textSize[key] = if (sz == null) {
                        occ.sizePt to occ.sizePt
                    } else {
                        minOf(sz.first, occ.sizePt) to maxOf(sz.second, occ.sizePt)
                    }
                }
            }

            val annotations = annotCount.map { (subtype, counts) ->
                AnnotationCandidate(subtype, counts.first, counts.second, annotSample[subtype].orEmpty())
            }.sortedByDescending { it.occurrences }

            val xobjects = xobjMap.map { (name, v) ->
                XObjectCandidate(name, v.first, v.second, v.third)
            }.sortedByDescending { it.pageCount }

            val texts = textMap.map { (text, c) ->
                val sz = textSize[text] ?: (0f to 0f)
                TextCandidate(text, c[0], c[1], sz.first, sz.second)
            }.filter { it.text.isNotBlank() }
                .sortedByDescending { it.occurrences }

            return Result(doc.numberOfPages, annotations, xobjects, texts, pages)
        }
    }

    // ---------------------------------------------------------------- 内容流

    private fun contentTokens(page: PDPage): List<Any> = runCatching {
        val out = ArrayList<Any>()
        page.contentStreams.forEach { cs ->
            val parser = PDFStreamParser(cs)
            parser.parse()
            out.addAll(parser.tokens)
        }
        out
    }.getOrElse { emptyList() }

    /** 统计内容流里实际绘制了哪些 XObject：`/Name Do` */
    private fun drawnXObjectNames(tokens: List<Any>): Map<String, Int> {
        val map = HashMap<String, Int>()
        var lastName: String? = null
        for (t in tokens) {
            if (t is COSName) {
                lastName = t.name
            } else if (t is Operator && t.name == "Do") {
                lastName?.let { map[it] = (map[it] ?: 0) + 1 }
                lastName = null
            } else {
                lastName = null
            }
        }
        return map
    }

    /** 一次文字绘制的信息 */
    data class TextOccurrence(val text: String, val sizePt: Float, val x: Float, val y: Float)

    /** 解析一页里的所有文字绘制（含字体解码） */
    fun collectText(doc: PDDocument, page: PDPage): List<TextOccurrence> {
        val tokens = contentTokens(page)
        if (tokens.isEmpty()) return emptyList()
        val res = runCatching { page.resources }.getOrNull()

        val out = ArrayList<TextOccurrence>()
        var font: PDFont? = null
        var fontSize = 0f
        var tx = 0f
        var ty = 0f
        var pendingName: COSName? = null
        var pendingNumbers = ArrayList<Float>(6)

        // 注意：必须是「按下标」遍历。PDFStreamParser 的 Operator 实例可能被复用，
        // 用 tokens.indexOf(op) 会一直命中第一个同名操作符，导致所有文字都解析成第一段。
        for (idx in tokens.indices) {
            val t = tokens[idx]
            when (t) {
                is COSName -> pendingName = t
                is com.tom_roush.pdfbox.cos.COSNumber -> {
                    pendingNumbers.add(t.floatValue())
                    if (pendingNumbers.size > 6) pendingNumbers.removeAt(0)
                }

                is Operator -> {
                    when (t.name) {
                        "Tf" -> {
                            val fname = pendingName
                            font = runCatching { fname?.let { res?.getFont(it) } }.getOrNull()
                            fontSize = pendingNumbers.lastOrNull() ?: fontSize
                        }

                        "Tm" -> {
                            if (pendingNumbers.size >= 6) {
                                tx = pendingNumbers[4]
                                ty = pendingNumbers[5]
                            }
                        }

                        "Td", "TD" -> {
                            if (pendingNumbers.size >= 2) {
                                tx += pendingNumbers[pendingNumbers.size - 2]
                                ty += pendingNumbers[pendingNumbers.size - 1]
                            }
                        }

                        "Tj", "'", "\"" -> {
                            val s = tokens.getOrNull(idx - 1) as? COSString
                            val decoded = decode(font, s)
                            if (decoded.isNotBlank()) {
                                out += TextOccurrence(decoded, fontSize, tx, ty)
                            }
                        }

                        "TJ" -> {
                            val arr = tokens.getOrNull(idx - 1) as? COSArray
                            if (arr != null) {
                                val sb = StringBuilder()
                                for (e in arr) {
                                    if (e is COSString) {
                                        sb.append(decode(font, e))
                                    }
                                }
                                if (sb.isNotBlank()) {
                                    out += TextOccurrence(sb.toString(), fontSize, tx, ty)
                                }
                            }
                        }
                    }
                    pendingName = null
                    pendingNumbers = ArrayList(6)
                }

                else -> Unit
            }
        }
        return out
    }


    private fun decode(font: PDFont?, s: COSString?): String {
        if (font == null || s == null) return ""
        return runCatching { decodeBytes(font, s.bytes) }.getOrElse { "" }
    }

    /**
     * 内容流字节 → Unicode。
     *
     * PDFBox-Android 没有 `toUnicode(byte[])`，自己按字体类型拆码：
     * - Type0 / CID 字体：2 字节一个码（Identity-H、UniGB-UCS2-H 等双字节 CMap）
     * - 简单字体：1 字节一个码
     */
    internal fun decodeBytes(font: PDFont, bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size)
        if (font is com.tom_roush.pdfbox.pdmodel.font.PDType0Font) {
            var i = 0
            while (i + 1 < bytes.size) {
                val code = ((bytes[i].toInt() and 0xFF) shl 8) or (bytes[i + 1].toInt() and 0xFF)
                runCatching { font.toUnicode(code) }.getOrNull()?.let { sb.append(it) }
                i += 2
            }
            if (i < bytes.size) {
                runCatching { font.toUnicode(bytes[i].toInt() and 0xFF) }
                    .getOrNull()?.let { sb.append(it) }
            }
        } else {
            for (b in bytes) {
                runCatching { font.toUnicode(b.toInt() and 0xFF) }
                    .getOrNull()?.let { sb.append(it) }
            }
        }
        return sb.toString()
    }

    // 供移除器复用
    internal fun tokensOf(page: PDPage): List<Any> = contentTokens(page)
    internal fun drawnNames(tokens: List<Any>): Map<String, Int> = drawnXObjectNames(tokens)
    internal fun decodeWith(font: PDFont?, s: COSBase?): String {
        val str = s as? COSString ?: return ""
        return decode(font, str)
    }
}