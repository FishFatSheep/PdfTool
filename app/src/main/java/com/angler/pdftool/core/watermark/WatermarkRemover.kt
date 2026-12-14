package com.angler.pdftool.core.watermark

import android.util.Log
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdfwriter.ContentStreamWriter
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import java.io.File

/**
 * 去水印执行器。
 *
 * 支持三类（对应 [WatermarkScanner] 的三种候选）：
 * - 注释型：从页面 `/Annots` 删除
 * - XObject 型：删除内容流里的 `/Name Do` 绘制指令（资源项保留，无害）
 * - 内联文字型：按用户给的文字匹配 `Tj`/`TJ`，删除整块 BT/ET 或只删文字指令
 *
 * 内容流用 [PDFStreamParser] 解析成 token，过滤后用 [ContentStreamWriter] 写回原文件流，
 * 其它绘制指令原样保留，所以正文不会丢。
 */
object WatermarkRemover {

    private const val TAG = "WatermarkRemover"

    data class Plan(
        /** 要删除的注释子类型（"Watermark" / "Stamp" …） */
        val annotationSubtypes: Set<String> = emptySet(),
        /** 要删除的 XObject 资源名 */
        val xobjectNames: Set<String> = emptySet(),
        /** 要删除的水印文字（包含匹配） */
        val texts: Set<String> = emptySet(),
        /** true = 含匹配文字的整个 BT/ET 块删掉；false = 只删 Tj/TJ */
        val wholeTextBlock: Boolean = true,
        val pageSelection: PageSelection = PageSelection.All,
    ) {
        val isEmpty: Boolean
            get() = annotationSubtypes.isEmpty() && xobjectNames.isEmpty() && texts.isEmpty()
    }

    data class Result(
        val ok: Boolean,
        val pagesModified: Int = 0,
        val annotationsRemoved: Int = 0,
        val xobjectsRemoved: Int = 0,
        val textOpsRemoved: Int = 0,
        val message: String? = null,
    )

    fun apply(
        source: File,
        output: File,
        plan: Plan,
        memory: MemoryUsageSetting,
        /** 源 PDF 的打开密码（批量/加密源用） */
        password: String? = null,
    ): Result {
        if (plan.isEmpty) return Result(false, message = "没有选择要删除的内容")

        return try {
            var pagesModified = 0
            var annotsRemoved = 0
            var xobjRemoved = 0
            var textOpsRemoved = 0

            PDDocument.load(source, password ?: "", memory).use { doc ->
                // 带密码打开的文件仍保留加密字典，保存前必须移除
                if (doc.isEncrypted) doc.isAllSecurityToBeRemoved = true
                val targets = plan.pageSelection.resolve(doc.numberOfPages)

                for (index in targets) {
                    if (index < 0 || index >= doc.numberOfPages) continue
                    val page = doc.getPage(index)
                    var touched = false

                    // ---------- ① 注释 ----------
                    if (plan.annotationSubtypes.isNotEmpty()) {
                        val n = removeAnnotations(page, plan.annotationSubtypes)
                        if (n > 0) {
                            annotsRemoved += n
                            touched = true
                        }
                    }

                    // ---------- ②③ 内容流 ----------
                    if (plan.xobjectNames.isNotEmpty() || plan.texts.isNotEmpty()) {
                        val r = rewriteContent(doc, page, plan)
                        xobjRemoved += r.xobjects
                        textOpsRemoved += r.textOps
                        if (r.xobjects > 0 || r.textOps > 0) touched = true
                    }

                    if (touched) pagesModified++
                }

                output.parentFile?.mkdirs()
                doc.save(output)
            }

            if (pagesModified == 0) {
                return Result(false, message = "没有找到可删除的内容")
            }

            // 校验：输出能打开、页数一致
            val srcPages = PDDocument.load(source, password ?: "").use { it.numberOfPages }
            val outPages = PDDocument.load(output).use { it.numberOfPages }
            if (srcPages != outPages) {
                return Result(false, message = "页数异常：源 $srcPages 页，输出 $outPages 页")
            }

            Result(
                ok = true,
                pagesModified = pagesModified,
                annotationsRemoved = annotsRemoved,
                xobjectsRemoved = xobjRemoved,
                textOpsRemoved = textOpsRemoved,
            )
        } catch (e: Throwable) {
            Log.w(TAG, "去水印失败: ${e.message}", e)
            Result(false, message = e.message ?: e.javaClass.simpleName)
        }
    }

    // ---------------------------------------------------------------- 注释

    private fun removeAnnotations(page: PDPage, subtypes: Set<String>): Int {
        val annots = page.cosObject.getCOSArray(COSName.ANNOTS) ?: return 0
        var removed = 0
        var i = annots.size() - 1
        while (i >= 0) {
            val dict = annots.getObject(i) as? COSDictionary
            val subtype = dict?.getCOSName(COSName.SUBTYPE)?.name
            if (subtype != null && subtype in subtypes) {
                annots.remove(i)
                removed++
            }
            i--
        }
        if (annots.size() == 0) page.cosObject.removeItem(COSName.ANNOTS)
        return removed
    }

    // ---------------------------------------------------------------- 内容流

    private data class ContentStats(val xobjects: Int, val textOps: Int)

    private fun rewriteContent(doc: PDDocument, page: PDPage, plan: Plan): ContentStats {
        var xobjTotal = 0
        var textTotal = 0

        val res = runCatching { page.resources }.getOrNull()
        // 每个水印对象在本页内容流里还剩几处引用
        val remaining = HashMap<String, Int>()

        page.contentStreams.forEach { stream ->
            val parser = PDFStreamParser(stream)
            parser.parse()
            val tokens = parser.tokens
            if (tokens.isEmpty()) return@forEach

            val (kept, stats) = filterTokens(tokens, res, plan)
            if (stats.xobjects == 0 && stats.textOps == 0) return@forEach

            xobjTotal += stats.xobjects
            textTotal += stats.textOps

            // 写回同一个内容流（覆盖）
            stream.createOutputStream(COSName.FLATE_DECODE).use { out ->
                ContentStreamWriter(out).writeTokens(kept)
            }

            plan.xobjectNames.forEach { name ->
                remaining[name] = (remaining[name] ?: 0) + countDo(kept, name)
            }
        }

        // 资源字典里已无引用的水印对象一并清掉（否则文件里还留着它）
        if (res != null && plan.xobjectNames.isNotEmpty()) {
            val xobjDict = res.cosObject.getCOSDictionary(COSName.XOBJECT)
            plan.xobjectNames.forEach { name ->
                if ((remaining[name] ?: 0) == 0) {
                    xobjDict?.removeItem(COSName.getPDFName(name))
                }
            }
        }
        return ContentStats(xobjTotal, textTotal)
    }

    /** 统计内容流里还剩几处 `/Name Do` */
    private fun countDo(tokens: List<Any>, name: String): Int {
        var n = 0
        for (i in 1 until tokens.size) {
            val op = tokens[i]
            if (op is Operator && op.name == "Do") {
                val prev = tokens[i - 1]
                if (prev is COSName && prev.name == name) n++
            }
        }
        return n
    }

    @Suppress("UNCHECKED_CAST")
    private fun filterTokens(
        tokens: List<Any>,
        res: com.tom_roush.pdfbox.pdmodel.PDResources?,
        plan: Plan,
    ): Pair<List<Any>, ContentStats> {
        val kept = ArrayList<Any>(tokens.size)
        var font: PDFont? = null
        var xobjCount = 0
        var textCount = 0

        var blockStart = -1          // kept 里 BT 的位置
        var blockHasMatch = false    // 整块是否含匹配文字

        var i = 0
        while (i < tokens.size) {
            val t = tokens[i]

            if (t !is Operator) {
                kept.add(t)
                i++
                continue
            }

            when (t.name) {
                "Tf" -> {
                    // 操作数：/FontName size
                    val name = kept.lastOrNull { it is COSName } as? COSName
                    font = runCatching { name?.let { res?.getFont(it) } }.getOrNull()
                    kept.add(t)
                    i++
                    continue
                }

                "BT" -> {
                    blockStart = kept.size
                    blockHasMatch = false
                    kept.add(t)
                    i++
                    continue
                }

                "ET" -> {
                    if (blockStart >= 0 && plan.wholeTextBlock && blockHasMatch) {
                        // 整块删除（含 BT..ET）
                        while (kept.size > blockStart) kept.removeAt(kept.size - 1)
                        textCount++
                    } else {
                        kept.add(t)
                    }
                    blockStart = -1
                    blockHasMatch = false
                    i++
                    continue
                }

                "Tj", "'", "\"" -> {
                    val s = kept.lastOrNull() as? COSString
                    val decoded = decode(font, s)
                    if (matches(decoded, plan.texts)) {
                        blockHasMatch = true
                        if (!plan.wholeTextBlock) {
                            kept.removeAt(kept.size - 1)   // 删字符串操作数
                            textCount++
                        } else {
                            kept.add(t)
                        }
                    } else {
                        kept.add(t)
                    }
                    i++
                    continue
                }

                "TJ" -> {
                    val arr = kept.lastOrNull() as? COSArray
                    val decoded = decodeArray(font, arr)
                    if (matches(decoded, plan.texts)) {
                        blockHasMatch = true
                        if (!plan.wholeTextBlock) {
                            kept.removeAt(kept.size - 1)   // 删数组操作数
                            textCount++
                        } else {
                            kept.add(t)
                        }
                    } else {
                        kept.add(t)
                    }
                    i++
                    continue
                }

                "Do" -> {
                    val name = kept.lastOrNull() as? COSName
                    if (name != null && name.name in plan.xobjectNames) {
                        kept.removeAt(kept.size - 1)       // 删 /Name
                        xobjCount++
                    } else {
                        kept.add(t)
                    }
                    i++
                    continue
                }
            }

            kept.add(t)
            i++
        }

        return kept to ContentStats(xobjCount, textCount)
    }

    private fun matches(decoded: String, targets: Set<String>): Boolean {
        if (decoded.isBlank() || targets.isEmpty()) return false
        val flat = decoded.replace(Regex("\\s+"), "")
        return targets.any { it.isNotBlank() && flat.contains(it.replace(Regex("\\s+"), "")) }
    }

    private fun decode(font: PDFont?, s: COSString?): String {
        if (font == null || s == null) return ""
        return runCatching { WatermarkScanner.decodeBytes(font, s.bytes) }.getOrElse { "" }
    }

    private fun decodeArray(font: PDFont?, arr: COSArray?): String {
        if (arr == null) return ""
        val sb = StringBuilder()
        for (e in arr) {
            if (e is COSString) sb.append(decode(font, e))
        }
        return sb.toString()
    }
}