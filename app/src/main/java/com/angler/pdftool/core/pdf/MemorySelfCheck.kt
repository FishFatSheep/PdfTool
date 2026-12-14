package com.angler.pdftool.core.pdf

import com.angler.pdftool.core.whiteboard.WbPage
import com.angler.pdftool.core.font.FontProvider
import com.angler.pdftool.core.security.PdfSecurity
import com.angler.pdftool.core.ink.Sticker
import com.angler.pdftool.core.settings.SettingsStore
import com.angler.pdftool.core.ink.PageInk
import com.angler.pdftool.core.ink.NormPoint
import com.angler.pdftool.core.ink.InkTool
import com.angler.pdftool.core.ink.InkStroke
import com.angler.pdftool.core.ink.InkExporter
import android.graphics.Bitmap
import android.os.Debug
import android.net.Uri
import com.angler.pdftool.core.checkpoint.CheckpointStore
import com.angler.pdftool.core.checkpoint.OverwriteJournal
import com.angler.pdftool.core.io.FileAccess
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.io.ScratchFile
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.util.Random

/**
 * 内存方案地基自检（设计文档 4.5.10 的 4 个必验项）。
 *
 * 注意：测试数据必须用**不可压缩**内容（随机噪声图片）。
 * PDFBox 的 PDPageContentStream 默认 Flate 压缩文本，
 * 用重复文本来测「大文档」会得到 48 KB 的假象（v3.6 首次自检就踩了这个坑）。
 */
object MemorySelfCheck {

    private const val MB = 1024L * 1024L

    /**
     * 自检项目清单 —— 单一数据源。
     * 按钮文案与「将检查什么」的说明都从这里取，避免再出现「写 4 项实际 5 项」的不一致。
     */
    val itemNames: List<String> = listOf(
        "① 磁盘溢出缓冲可用性",
        "② 导入后能否安全关闭源文件",
        "③ 合并策略会不会丢内容",
        "④ 内容流重压缩正确性",
        "⑤ 合并 + 尺寸统一端到端",
        "⑥ 图片转 PDF 不留白尺寸模式",
        "⑦ 覆盖中断的 journal 恢复",
        "⑧ 检查点中断后续传",
        "⑨ 涂鸦导出坐标（含旋转页）",
        "⑩ 加密 / 解密往返",
        "⑪ 字体加载与中文导出",
        "⑫ 白板导出（中文/粗斜体/图片）",
        "⑬ 插入到已有 PDF",
        "⑭ 水印（文字/平铺/指定页）",
        "⑮ 去水印（注释/对象/内联文字）",
        "⑯ 批量处理（串行/失败不中断/预算跳过）",
        "⑰ 统一 PDF 密码处理（探测/引擎带密码/中文文案）",
    )

    val checkCount: Int get() = itemNames.size

    data class Item(val name: String, val ok: Boolean, val detail: String)

    fun run(fileAccess: FileAccess): List<Item> {
        val results = mutableListOf<Item>()
        val work = File(fileAccess.cacheDir, "selfcheck").apply {
            deleteRecursively(); mkdirs()
        }
        try {
            results += checkScratchFileDirect(fileAccess, work)
            results += checkImportPageClose(work)
            results += checkHeapCap(fileAccess, work)
            results += checkRecompress(work)
            results += checkMerger(fileAccess, work)
            results += checkImageModes(fileAccess, work)
            results += checkJournalRecovery(fileAccess, work)
            results += checkCheckpoint(fileAccess, work)
            results += checkInkExport(fileAccess, work)
            results += checkSecurity(fileAccess, work)
            results += checkFonts(fileAccess, work)
            results += checkWhiteboard(fileAccess, work)
            results += checkInsertIntoPdf(fileAccess, work)
            results += checkWatermark(fileAccess, work)
            results += checkWatermarkRemove(work)
            results += checkBatch(fileAccess, work)
            results += checkPasswordHandling(fileAccess, work)
        } finally {
            runCatching { work.deleteRecursively() }
        }
        return results
    }

    // ---------------------------------------------------------------- 1

    /**
     * 地基 1：ScratchFile 是否真的把超限数据写到磁盘。
     *
     * 直接测机制：主内存 1MB，写 8MB 随机数据，看 scratch 目录是否出现文件。
     * 这条是整个「以时间换空间」方案的地基。
     */
    private fun checkScratchFileDirect(fileAccess: FileAccess, work: File): Item {
        val name = "① ScratchFile 真的溢出到磁盘"
        return try {
            val scratch = File(work, "scratch1").apply { mkdirs() }
            val mem = MemoryUsageSetting.setupMixed(1L * MB, 128L * MB).setTempDir(scratch)

            ScratchFile(mem).use { sf ->
                val buf = sf.createBuffer()
                val rnd = Random(42)
                val chunk = ByteArray(64 * 1024)
                // 8MB 不可压缩随机数据，主内存只有 1MB
                repeat(128) {
                    rnd.nextBytes(chunk)
                    buf.write(chunk)
                }
                buf.close()

                val files = scratch.listFiles()?.toList() ?: emptyList()
                val total = files.sumOf { it.length() }
                if (files.isEmpty()) {
                    Item(name, false, "写 8MB 后 scratch 目录仍为空 → 机制不生效")
                } else {
                    Item(
                        name, true,
                        "写 8MB 后产生 ${files.size} 个临时文件，共 ${fmt(total)}（主内存限 1MB）"
                    )
                }
            }
        } catch (e: Throwable) {
            Item(name, false, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- 2

    /** 地基 2：importPage 后立即 close 源文档，输出是否完整（含文字内容） */
    private fun checkImportPageClose(work: File): Item {
        val name = "② importPage 后可立即关闭源文档"
        return try {
            val sources = (1..3).map { idx ->
                File(work, "src_$idx.pdf").also { makeMarkedPdf(it, pages = 5, marker = "SRC$idx") }
            }

            val out = File(work, "merged.pdf")
            val mem = MemoryUsageSetting.setupMainMemoryOnly().setTempDir(work)

            PDDocument(mem).use { doc ->
                for (src in sources) {
                    // 关键：import 完立刻 close 源文档
                    PDDocument.load(src).use { s ->
                        for (i in 0 until s.numberOfPages) {
                            doc.importPage(s.getPage(i))
                        }
                    }
                }
                doc.save(out)
            }

            val pageCount = PDDocument.load(out).use { it.numberOfPages }
            val text = PDDocument.load(out).use { PDFTextStripper().getText(it) }
            val allMarkersPresent = (1..3).all { text.contains("SRC$it") }

            when {
                pageCount != 15 ->
                    Item(name, false, "页数不符：期望 15，实际 $pageCount（提前 close 导致内容丢失）")
                !allMarkersPresent ->
                    Item(name, false, "文字标记丢失，内容不完整")
                else ->
                    Item(name, true, "3 源 × 5 页 → $pageCount 页，文字标记完整，源文档均提前关闭")
            }
        } catch (e: Throwable) {
            Item(name, false, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- 3

    /**
     * 地基 3：堆占用是否真的被 setupMixed 封顶。
     *
     * 用随机噪声图片构造约 12MB 的 PDF（噪声不可压缩，接近真实扫描件），
     * 分别用「全内存」和「8MB 主内存 + 磁盘」加载，采样 PSS 峰值对比。
     */
    /**
     * 地基 3：合并时堆占用是否真的被 setupMixed 封顶。
     *
     * ⚠️ 重要发现（v3.6 实测）：PDFBox 是**懒解析**的 ——
     * `PDDocument.load()` 不会把整个文件读进堆，流数据留在源文件里按需读取。
     * 所以「加载大文件」本身不吃内存，真正的压力在**输出文档**
     * （importPage 把内容克隆成新对象，这些才需要驻留/溢出）。
     *
     * 因此本项测的是「合并」这个真实工作负载。
     */
    private fun checkHeapCap(fileAccess: FileAccess, work: File): Item {
        val name = "③ 合并策略：关源是否会丢内容"
        return try {
            val sources = (1..4).map { i ->
                File(work, "src_$i.pdf").also { makeNoisePdf(it, pages = 6, edge = 900) }
            }
            val totalSrc = sources.sumOf { it.length() }
            val expectedPages = 24

            // ---- A：importPage + 立即关源（原设计） ----
            val outA = File(work, "mA.pdf")
            val resA = runCatching {
                val scratch = File(work, "sA").apply { mkdirs() }
                PDDocument(
                    MemoryUsageSetting.setupMixed(4L * MB, 512L * MB).setTempDir(scratch)
                ).use { doc ->
                    for (src in sources) {
                        PDDocument.load(src).use { s ->
                            for (i in 0 until s.numberOfPages) doc.importPage(s.getPage(i))
                        }
                    }
                    doc.save(outA)
                }
            }

            // ---- B：importPage + 源头保持打开到保存完 ----
            val outB = File(work, "mB.pdf")
            val resB = runCatching {
                val scratch = File(work, "sB").apply { mkdirs() }
                val opened = sources.map { PDDocument.load(it) }
                try {
                    PDDocument(
                        MemoryUsageSetting.setupMixed(4L * MB, 512L * MB).setTempDir(scratch)
                    ).use { doc ->
                        for (s in opened) {
                            for (i in 0 until s.numberOfPages) doc.importPage(s.getPage(i))
                        }
                        doc.save(outB)
                    }
                } finally {
                    opened.forEach { runCatching { it.close() } }
                }
            }

            // ---- C：LayerUtility 导入为 Form，立即绘制后再关源 ----
            val outC = File(work, "mC.pdf")
            val resC = runCatching {
                val scratch = File(work, "sC").apply { mkdirs() }
                PDDocument(
                    MemoryUsageSetting.setupMixed(4L * MB, 512L * MB).setTempDir(scratch)
                ).use { doc ->
                    val layerUtil = com.tom_roush.pdfbox.multipdf.LayerUtility(doc)
                    for (src in sources) {
                        PDDocument.load(src).use { s ->
                            for (i in 0 until s.numberOfPages) {
                                val form = layerUtil.importPageAsForm(s, i)
                                val page = PDPage(s.getPage(i).mediaBox)
                                doc.addPage(page)
                                PDPageContentStream(doc, page).use { cs -> cs.drawForm(form) }
                            }
                        }
                    }
                    doc.save(outC)
                }
            }

            fun stat(f: File): Triple<Int, Long, String> {
                if (!f.exists()) return Triple(-1, 0L, "无文件")
                val pages = runCatching { PDDocument.load(f).use { it.numberOfPages } }.getOrDefault(-1)
                return Triple(pages, f.length(), "")
            }

            val (pA, sA, _) = stat(outA)
            val (pB, sB, _) = stat(outB)
            val (pC, sC, _) = stat(outC)

            // 判定标准：页数正确 且 输出体积接近源（≥70%），才算内容完整
            val okA = pA == expectedPages && sA >= totalSrc * 7 / 10
            val okB = pB == expectedPages && sB >= totalSrc * 7 / 10
            val okC = pC == expectedPages && sC >= totalSrc * 7 / 10

            val err = listOfNotNull(
                resA.exceptionOrNull()?.let { "A异常:" + brief(it) },
                resB.exceptionOrNull()?.let { "B异常:" + brief(it) },
                resC.exceptionOrNull()?.let { "C异常:" + brief(it) },
            ).joinToString(" ")

            sources.forEach { it.delete() }
            outA.delete(); outB.delete(); outC.delete()
            listOf("sA", "sB", "sC").forEach { File(work, it).deleteRecursively() }

            val ok = okC
            Item(
                name, ok,
                "源 ${fmt(totalSrc)}/${expectedPages}页｜" +
                    "A关源 ${pA}页 ${fmt(sA)} ${if (okA) "✅" else "❌丢内容"}｜" +
                    "B开源 ${pB}页 ${fmt(sB)} ${if (okB) "✅" else "❌"}｜" +
                    "C Form立即绘制后关源 ${pC}页 ${fmt(sC)} ${if (okC) "✅" else "❌"}" +
                    if (err.isEmpty()) "" else "｜$err"
            )
        } catch (e: Throwable) {
            Item(name, false, brief(e))
        }
    }

    // ---------------------------------------------------------------- 4

    /**
     * 地基 4：未压缩的内容流能否被重压缩，且重压缩后内容仍正常。
     *
     * 直接手工构造一个无 /Filter 的 COSStream，避免依赖 PDFBox 保存时的压缩行为。
     */
    private fun checkRecompress(work: File): Item {
        val name = "④ 内容流重压缩后仍正常"
        return try {
            val out = File(work, "rc_out.pdf")
            val mem = MemoryUsageSetting.setupMainMemoryOnly().setTempDir(work)

            var before = 0
            var recompressed = 0
            PDDocument(mem).use { doc ->
                repeat(6) { p ->
                    val page = PDPage(PDRectangle.A4)
                    doc.addPage(page)
                    // 手工构造未压缩内容流
                    val stream = doc.document.createCOSStream()
                    val body = "BT /F1 14 Tf 60 760 Td (RC page ${p + 1}) Tj ET"
                    stream.createRawOutputStream().use { it.write(body.toByteArray()) }
                    page.cosObject.setItem(
                        com.tom_roush.pdfbox.cos.COSName.CONTENTS, stream
                    )
                }
                before = countUnfilteredContentStreams(doc)
                recompressed = recompressContents(doc)
                doc.save(out)
            }

            val pages = PDDocument.load(out).use { it.numberOfPages }
            val text = runCatching {
                PDDocument.load(out).use { PDFTextStripper().getText(it) }
            }.getOrDefault("")

            when {
                before != 6 -> Item(name, false, "测试前提不成立：未压缩流数 $before（期望 6）")
                recompressed == 0 -> Item(name, false, "未压缩任何流（重压缩逻辑没生效）")
                pages != 6 -> Item(name, false, "页数不符：$pages")
                !text.contains("RC") -> Item(name, false, "重压缩后文字丢失")
                else -> Item(
                    name, true,
                    "重压缩 $recompressed/6 个内容流；输出 ${fmt(out.length())}；$pages 页文字完整"
                )
            }
        } catch (e: Throwable) {
            Item(name, false, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- 工具

    /**
     * 地基 5：PageMerger 端到端 —— 三种尺寸策略下页数与尺寸是否正确。
     * 这是第一个真正走「用户路径」的验证。
     */
    private fun checkMerger(fileAccess: FileAccess, work: File): Item {
        val name = "⑤ PageMerger 端到端（含尺寸统一）"
        return try {
            val a4 = File(work, "p_a4.pdf").also { makeSizedPdf(it, PDRectangle.A4, 4, "A4") }
            val a5 = File(work, "p_a5.pdf").also { makeSizedPdf(it, PDRectangle.A5, 4, "A5") }
            val letter = File(work, "p_letter.pdf").also { makeSizedPdf(it, PDRectangle.LETTER, 4, "LT") }

            val pages = listOf(a4, a5, letter).flatMap { f ->
                (0 until 4).map { PageRef(f, it) }
            }
            val merger = PageMerger(fileAccess)

            // KEEP：各页尺寸保持原样
            val outKeep = File(work, "out_keep.pdf")
            val rKeep = merger.merge(pages, SizeStrategy(base = SizeBase.KEEP), outKeep)
            val sizesKeep = pageSizesOf(outKeep)

            // MAX + 居中 + 等比
            val outMax = File(work, "out_max.pdf")
            val rMax = merger.merge(
                pages,
                SizeStrategy(SizeBase.MAX, HAlign.CENTER, VAlign.CENTER, ScaleMode.FIT),
                outMax,
            )
            val sizesMax = pageSizesOf(outMax)

            // MIN + 左下 + 拉伸
            val outMin = File(work, "out_min.pdf")
            val rMin = merger.merge(
                pages,
                SizeStrategy(SizeBase.MIN, HAlign.LEFT, VAlign.BOTTOM, ScaleMode.STRETCH),
                outMin,
            )
            val sizesMin = pageSizesOf(outMin)

            val maxW = maxOf(PDRectangle.A4.width, PDRectangle.A5.width, PDRectangle.LETTER.width)
            val maxH = maxOf(PDRectangle.A4.height, PDRectangle.A5.height, PDRectangle.LETTER.height)
            val minW = minOf(PDRectangle.A4.width, PDRectangle.A5.width, PDRectangle.LETTER.width)
            val minH = minOf(PDRectangle.A4.height, PDRectangle.A5.height, PDRectangle.LETTER.height)

            val keepOk = rKeep.ok && rKeep.pageCount == 12 &&
                sizesKeep.distinct().size == 3      // 三种尺寸都还在
            val maxOk = rMax.ok && rMax.pageCount == 12 &&
                sizesMax.all { kotlin.math.abs(it.first - maxW) < 1f && kotlin.math.abs(it.second - maxH) < 1f }
            val minOk = rMin.ok && rMin.pageCount == 12 &&
                sizesMin.all { kotlin.math.abs(it.first - minW) < 1f && kotlin.math.abs(it.second - minH) < 1f }

            listOf(a4, a5, letter, outKeep, outMax, outMin).forEach { it.delete() }

            val ok = keepOk && maxOk && minOk
            Item(
                name, ok,
                "KEEP ${rKeep.pageCount}页/${sizesKeep.distinct().size}种尺寸${mark(keepOk)}" +
                    "｜MAX ${rMax.pageCount}页→${fmtSize(sizesMax.firstOrNull())}${mark(maxOk)}" +
                    "｜MIN ${rMin.pageCount}页→${fmtSize(sizesMin.firstOrNull())}${mark(minOk)}" +
                    listOfNotNull(rKeep.message, rMax.message, rMin.message)
                        .joinToString("") { "｜$it" }
            )
        } catch (e: Throwable) {
            Item(name, false, brief(e))
        }
    }

    private fun mark(ok: Boolean) = if (ok) "✅" else "❌"

    private fun fmtSize(s: Pair<Float, Float>?): String =
        s?.let { String.format("%.0f×%.0f", it.first, it.second) } ?: "?"

    /**
     * 地基 6：图片转 PDF 的「统一宽度竖排 / 统一高度」不留白模式。
     * 用 640×480（横）和 480×640（竖）两张图验证比例计算。
     */
    private fun checkImageModes(fileAccess: FileAccess, work: File): Item {
        val name = "⑥ 图片转 PDF 不留白尺寸模式"
        return try {
            val land = File(work, "img_land.png")
            val port = File(work, "img_port.png")
            makeSolidPng(land, 640, 480, 0xFFE04040.toInt())
            makeSolidPng(port, 480, 640, 0xFF40A060.toInt())
            val files = listOf(land, port)

            // 统一宽度：W = max(640,480) = 640，H 按各自比例
            //   横 640×480 → 640×480     竖 480×640 → 640×853.3
            val outW = File(work, "out_uniform_w.pdf")
            val rW = Image2PdfBuilder(fileAccess).build(files, ImagePageSize.UNIFORM_WIDTH, outW)
            val sizesW = pageSizesOf(outW)

            // 统一高度：H = max(480,640) = 640，W 按各自比例
            //   横 640×480 → 853.3×640   竖 480×640 → 480×640
            val outH = File(work, "out_uniform_h.pdf")
            val rH = Image2PdfBuilder(fileAccess).build(files, ImagePageSize.UNIFORM_HEIGHT, outH)
            val sizesH = pageSizesOf(outH)

            fun near(a: Float, b: Float) = kotlin.math.abs(a - b) < 2f

            val okW = rW.ok && sizesW.size == 2 &&
                near(sizesW[0].first, 640f) && near(sizesW[0].second, 480f) &&
                near(sizesW[1].first, 640f) && near(sizesW[1].second, 853f)

            val okH = rH.ok && sizesH.size == 2 &&
                near(sizesH[0].first, 853f) && near(sizesH[0].second, 640f) &&
                near(sizesH[1].first, 480f) && near(sizesH[1].second, 640f)

            listOf(land, port, outW, outH).forEach { runCatching { it.delete() } }

            fun show(l: List<Pair<Float, Float>>) =
                l.joinToString("/") { String.format("%.0f×%.0f", it.first, it.second) }

            Item(
                name, okW && okH,
                "统一宽度 ${show(sizesW)} ${mark(okW)}｜统一高度 ${show(sizesH)} ${mark(okH)}",
            )
        } catch (e: Throwable) {
            Item(name, false, brief(e))
        }
    }

    /**
     * 地基 12：白板导出。
     *
     * 造一个白板页（中文常规 + 宋体加粗斜体 + 一张图）→ 导出 →
     * ① PDFTextStripper 能读回中文
     * ② 页尺寸 = 设定值
     * ③ 字体只嵌入一次（不因多个文字框重复嵌入）
     * ④ 图片进去了
     */
    /**
     * ⑬ 模式 B：在原 PDF 位置插入白板页后导出。
     *
     * 校验：总页数、白板页尺寸、原页尺寸、**原页文字仍可抽取**（importPage 保真）、白板页文字。
     */
    /**
     * ⑭ 水印：文字水印（平铺 / 单个 + 指定页）。
     *
     * 校验：
     * 1. 平铺全部页 → 每页都能读到水印文字，页数不变
     * 2. 单个 + 只选第 2–3 页 → **只有第 2/3 页能读到水印**，第 1/4 页读不到，原正文仍在
     */
    /**
     * ⑮ 去水印：注释型 / XObject 型 / 内联文字型 的检测与删除。
     *
     * 造一个 2 页文件，同时包含三种水印：
     * - 页面 /Annots 里一个 /Subtype /Watermark
     * - 每页画同一个 Form XObject（XO-MARK）
     * - 内容流里直接写一行旋转文字（WM-INLINE）
     * 正文标记 BODY-TEXT 必须保留。
     */
    /**
     * ⑯ 批量处理：串行执行、单个失败不中断、超出内存预算的跳过。
     *
     * 造 2 个正常 PDF + 1 个损坏文件 + 1 个「超预算」文件：
     * - 正常的 2 个 → SUCCESS，输出文件名符合命名规则，水印可回读
     * - 损坏的 1 个 → FAILED，**不影响后续**
     * - 超预算的 1 个 → SKIPPED（不进入处理）
     */
    /**
     * ⑰ 统一 PDF 密码处理：
     * - `PdfOpen.probe` 能区分 正常 / 需要密码 / 损坏
     * - 引擎带密码可处理加密源（加水印）
     * - 加密功能对已加密源给中文提示
     */
    private fun checkPasswordHandling(fileAccess: FileAccess, work: File): Item {
        val name = "⑰ 统一 PDF 密码处理（探测/引擎带密码/中文文案）"
        return try {
            val mem = MemoryProfile.mainMemoryOnly(work)
            val pwd = "open123"

            // 1) 正常 PDF
            val plain = File(work, "pwd_plain.pdf")
            PDDocument().use { doc ->
                val page = PDPage(PDRectangle.A4)
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 14f)
                    cs.newLineAtOffset(60f, 760f)
                    cs.showText("PWD-PLAIN")
                    cs.endText()
                }
                doc.save(plain)
            }

            // 2) 有打开密码的 PDF
            val enc = File(work, "pwd_enc.pdf")
            PDDocument().use { doc ->
                val page = PDPage(PDRectangle.A4)
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 14f)
                    cs.newLineAtOffset(60f, 760f)
                    cs.showText("PWD-ENC")
                    cs.endText()
                }
                val ap = com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission()
                val policy = com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy(
                    "owner123", pwd, ap,
                ).apply {
                    encryptionKeyLength = 128
                    isPreferAES = true
                }
                doc.protect(policy)
                doc.save(enc)
            }

            // 3) 损坏文件
            val broken = File(work, "pwd_broken.pdf")
            broken.writeText("definitely not a pdf")

            // ---------- 探测 ----------
            val plainState = com.angler.pdftool.core.pdf.PdfOpen.probe(plain, null, mem)
            val encState = com.angler.pdftool.core.pdf.PdfOpen.probe(enc, null, mem)
            val brokenState = com.angler.pdftool.core.pdf.PdfOpen.probe(broken, null, mem)
            val probeOk = plainState == com.angler.pdftool.core.pdf.PdfOpen.LockState.OK &&
                encState == com.angler.pdftool.core.pdf.PdfOpen.LockState.NEED_PASSWORD &&
                brokenState == com.angler.pdftool.core.pdf.PdfOpen.LockState.BROKEN

            // ---------- 引擎带密码 ----------
            val wmOut = File(work, "pwd_wm_out.pdf")
            val cfg = com.angler.pdftool.core.watermark.WatermarkConfig(
                text = "PWD-WM",
                sizePct = 6.5f,
                layout = com.angler.pdftool.core.watermark.WatermarkLayout.SINGLE,
            ).normalized()
            val wmRes = com.angler.pdftool.core.watermark.WatermarkEngine.apply(
                fileAccess.appContext, enc, wmOut, cfg, mem, pwd,
            )
            val engineOk = wmRes.ok && runCatching {
                PDDocument.load(wmOut).use {
                    PDFTextStripper().getText(it).replace(Regex("\\s+"), "").contains("PWD-WM")
                }
            }.getOrDefault(false)
            // 失败时把原因带出来，便于定位（成功时为空）
            val engineDebug = if (engineOk) "" else "（ok=${wmRes.ok} msg=${wmRes.message} outExists=${wmOut.exists()}）"

            // ---------- 加密功能对已加密源给中文 ----------
            val enc2 = File(work, "pwd_enc2.pdf")
            val r = com.angler.pdftool.core.security.PdfSecurity.encrypt(
                source = enc,
                output = enc2,
                ownerPassword = "o2",
                userPassword = "u2",
                allowed = emptySet(),
                keyLength = 128,
                memory = mem,
            )
            val msgOk = !r.ok && (r.message ?: "").contains("已经有打开密码")

            // ---------- 文案 ----------
            val errMsg = com.angler.pdftool.core.pdf.PdfError.userMessage(
                IllegalArgumentException("Cannot decrypt PDF, the password is incorrect"),
            )
            val msgMapOk = errMsg == com.angler.pdftool.core.pdf.PdfError.MSG_NEED_PASSWORD

            plain.delete(); enc.delete(); broken.delete(); wmOut.delete(); enc2.delete()

            val ok = probeOk && engineOk && msgOk && msgMapOk
            val d = StringBuilder()
            d.append("探测${mark(probeOk)} 引擎带密码${mark(engineOk)}$engineDebug ")
            d.append("加密中文${mark(msgOk)} 文案映射${mark(msgMapOk)}")
            Item(name, ok, d.toString().trim())
        } catch (e: Throwable) {
            Item(name, false, brief(e))
        }
    }
    private fun checkBatch(fileAccess: FileAccess, work: File): Item {
        val name = "⑯ 批量处理（串行/失败不中断/预算跳过）"
        return try {
            val outDir = File(work, "batch_out").apply { mkdirs() }

            // 2 个正常 PDF（2 页，正文 BATCH-BODY）
            val good = (1..2).map { idx ->
                File(work, "batch_good$idx.pdf").also { f ->
                    PDDocument().use { doc ->
                        repeat(2) { p ->
                            val page = PDPage(PDRectangle.A4)
                            doc.addPage(page)
                            PDPageContentStream(doc, page).use { cs ->
                                cs.beginText()
                                cs.setFont(PDType1Font.HELVETICA, 14f)
                                cs.newLineAtOffset(60f, 760f)
                                cs.showText("BATCH-BODY $idx-${p + 1}")
                                cs.endText()
                            }
                        }
                        doc.save(f)
                    }
                }
            }

            // 1 个损坏文件
            val bad = File(work, "batch_bad.pdf")
            bad.writeText("this is definitely not a pdf")

            fun itemOf(f: File, peakOverride: Long? = null): com.angler.pdftool.core.batch.BatchItem {
                val size = f.length()
                return com.angler.pdftool.core.batch.BatchItem(
                    uri = android.net.Uri.fromFile(f),
                    displayName = f.name,
                    sizeBytes = size,
                    estimatedPeakBytes = peakOverride
                        ?: com.angler.pdftool.core.batch.BatchMemoryEstimator
                            .peakBytes(size, com.angler.pdftool.core.batch.BatchOp.WATERMARK),
                )
            }

            val items = mutableListOf(
                itemOf(good[0]),
                itemOf(bad),
                itemOf(good[1]),
                // 超预算：标一个 10GB 的峰值
                itemOf(good[0], peakOverride = 10L * 1024 * 1024 * 1024),
            )

            var processed = 0
            val policy = com.angler.pdftool.core.batch.BatchMemoryPolicy(
                budgetBytes = 1024L * 1024 * 1024,
                speed = com.angler.pdftool.core.batch.BatchSpeed.FULL,
            )
            val runner = com.angler.pdftool.core.batch.BatchRunner(
                policy = policy,
                onItem = { _, _ -> },
                availableBytes = { 1000L * 1024 * 1024 },
                onStall = { _, _ -> com.angler.pdftool.core.batch.BatchRunner.StallAction.SKIP },
                process = { item ->
                    val src = File(item.uri.path!!)
                    val cfg = com.angler.pdftool.core.watermark.WatermarkConfig(
                        text = "BATCH-WM",
                        sizePct = 6.5f,
                        layout = com.angler.pdftool.core.watermark.WatermarkLayout.SINGLE,
                        selection = com.angler.pdftool.core.watermark.PageSelection.All,
                    ).normalized()
                    val taken = outDir.listFiles()?.mapNotNull { it.name }?.toSet() ?: emptySet()
                    val outName = com.angler.pdftool.core.batch.BatchNaming.unique(
                        com.angler.pdftool.core.batch.BatchNaming.build(item.displayName, "_水印"),
                        taken,
                    )
                    val out = File(outDir, outName)
                    val r = com.angler.pdftool.core.watermark.WatermarkEngine.apply(
                        fileAccess.appContext, src, out, cfg,
                        MemoryProfile.mainMemoryOnly(work),
                    )
                    if (!r.ok) error(r.message ?: "导出失败")
                    processed++
                },
            )

            val summary = kotlinx.coroutines.runBlocking { runner.run(items, items.indices.toList()) }

            val outputs = outDir.listFiles()?.filter { it.name.endsWith("_水印.pdf") } ?: emptyList()
            val outPagesOk = outputs.size == 2 && outputs.all { f ->
                PDDocument.load(f).use { it.numberOfPages == 2 }
            }
            val wmTextOk = outputs.all { f ->
                PDDocument.load(f).use { PDFTextStripper().getText(it) }
                    .replace(Regex("\\s+"), "").contains("BATCH-WM")
            }
            val namingOk = outputs.map { it.name }.sorted() ==
                listOf("batch_good1_水印.pdf", "batch_good2_水印.pdf")
            val serialOk = summary.success == 2 && summary.failed == 1 && summary.skipped == 1
            val skipOk = items[3].status == com.angler.pdftool.core.batch.BatchStatus.SKIPPED
            val failedOk = items[1].status == com.angler.pdftool.core.batch.BatchStatus.FAILED

            val ok = outPagesOk && wmTextOk && namingOk && serialOk && skipOk && failedOk && processed == 2

            runCatching { outDir.deleteRecursively() }
            good.forEach { runCatching { it.delete() } }
            runCatching { bad.delete() }

            val d = StringBuilder()
            d.append("成功${summary.success}/失败${summary.failed}/跳过${summary.skipped}${mark(serialOk)} ")
            d.append("失败不中断${mark(failedOk)} 预算跳过${mark(skipOk)} ")
            d.append("输出${outputs.size}个${mark(outPagesOk)} 命名${mark(namingOk)} 水印${mark(wmTextOk)}")
            Item(name, ok, d.toString().trim())
        } catch (e: Throwable) {
            Item(name, false, brief(e))
        }
    }
    private fun checkWatermarkRemove(work: File): Item {
        val name = "⑮ 去水印（注释/对象/内联文字）"
        return try {
            val src = File(work, "wmr_src.pdf")
            val xobjName = "XoWm"

            PDDocument().use { doc ->
                repeat(2) { p ->
                    val page = PDPage(PDRectangle.A4)
                    doc.addPage(page)

                    // 正文
                    PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                        cs.beginText()
                        cs.setFont(PDType1Font.HELVETICA, 14f)
                        cs.newLineAtOffset(60f, 760f)
                        cs.showText("BODY-TEXT page ${p + 1}")
                        cs.endText()
                    }

                    // ③ 内联文字水印（旋转）
                    PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                        cs.saveGraphicsState()
                        cs.transform(com.tom_roush.pdfbox.util.Matrix.getRotateInstance(0.6, 300f, 400f))
                        cs.beginText()
                        cs.setFont(PDType1Font.HELVETICA, 40f)
                        cs.newLineAtOffset(200f, 380f)
                        cs.showText("WM-INLINE")
                        cs.endText()
                        cs.restoreGraphicsState()
                    }

                    // ② Form XObject 水印
                    val form = com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject(doc)
                    form.bBox = PDRectangle(0f, 0f, 400f, 200f)
                    // 必须显式给资源字典，否则 PDFormContentStream.setFont 会 NPE
                    form.resources = com.tom_roush.pdfbox.pdmodel.PDResources()
                    com.tom_roush.pdfbox.pdmodel.PDFormContentStream(form).use { cs ->
                        cs.beginText()
                        cs.setFont(PDType1Font.HELVETICA, 30f)
                        cs.newLineAtOffset(40f, 80f)
                        cs.showText("XO-MARK")
                        cs.endText()
                    }
                    val resources = page.resources ?: com.tom_roush.pdfbox.pdmodel.PDResources()
                    resources.put(COSName.getPDFName(xobjName), form)
                    page.cosObject.setItem(COSName.RESOURCES, resources.cosObject)
                    PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                        cs.drawForm(form)
                    }

                    // ① 注释水印
                    val annot = com.tom_roush.pdfbox.cos.COSDictionary()
                    annot.setItem(COSName.TYPE, COSName.ANNOT)
                    annot.setName(COSName.SUBTYPE, "Watermark")
                    annot.setItem(COSName.RECT, com.tom_roush.pdfbox.cos.COSArray().also {
                        it.add(com.tom_roush.pdfbox.cos.COSFloat(100f))
                        it.add(com.tom_roush.pdfbox.cos.COSFloat(100f))
                        it.add(com.tom_roush.pdfbox.cos.COSFloat(400f))
                        it.add(com.tom_roush.pdfbox.cos.COSFloat(300f))
                    })
                    annot.setString(COSName.CONTENTS, "ANNOT-WM")
                    val annots = page.cosObject.getCOSArray(COSName.ANNOTS)
                        ?: com.tom_roush.pdfbox.cos.COSArray().also {
                            page.cosObject.setItem(COSName.ANNOTS, it)
                        }
                    annots.add(annot)
                }
                doc.save(src)
            }

            val mem = MemoryProfile.pick(
                totalBytes = 0L,
                scratchDir = work,
                mode = SettingsStore.memoryMode,
                scratchLimit = SettingsStore.scratchLimit,
            )

            // ---------- 扫描 ----------
            val scan = com.angler.pdftool.core.watermark.WatermarkScanner.scan(src, mem)
            val hasAnnot = scan.annotations.any { it.subtype == "Watermark" }
            val hasXobj = scan.xobjects.any { it.name == xobjName }
            val hasText = scan.texts.any { it.text.contains("WM-INLINE") }
            val detectOk = hasAnnot && hasXobj && hasText

            if (!detectOk) {
                return Item(
                    name, false,
                    "检测失败（注释=$hasAnnot 对象=$hasXobj 内联=$hasText）" +
                        "，注释候选=${scan.annotations.map { it.subtype }} " +
                        "对象候选=${scan.xobjects.map { it.name }} " +
                        "文字候选=${scan.texts.map { it.text }.take(6)}",
                )
            }

            // ---------- 删除 ----------
            val out = File(work, "wmr_out.pdf")
            val plan = com.angler.pdftool.core.watermark.WatermarkRemover.Plan(
                annotationSubtypes = setOf("Watermark"),
                xobjectNames = setOf(xobjName),
                texts = setOf("WM-INLINE"),
                wholeTextBlock = true,
                pageSelection = com.angler.pdftool.core.watermark.PageSelection.All,
            )
            val r = com.angler.pdftool.core.watermark.WatermarkRemover.apply(src, out, plan, mem)
            if (!r.ok) return Item(name, false, "删除失败：${r.message}")

            // ---------- 校验 ----------
            val pages = PDDocument.load(out).use { it.numberOfPages }

            // 注释没了
            val annotLeft = PDDocument.load(out).use { d ->
                (0 until d.numberOfPages).sumOf { i ->
                    d.getPage(i).cosObject.getCOSArray(COSName.ANNOTS)?.size() ?: 0
                }
            }

            // /XoWm Do 没了
            var xobjDoLeft = 0
            PDDocument.load(out).use { d ->
                for (i in 0 until d.numberOfPages) {
                    val streams = d.getPage(i).contentStreams
                    while (streams.hasNext()) {
                        val parser = com.tom_roush.pdfbox.pdfparser.PDFStreamParser(streams.next())
                        parser.parse()
                        val toks = parser.tokens
                        for (k in 1 until toks.size) {
                            val op = toks[k]
                            if (op is com.tom_roush.pdfbox.contentstream.operator.Operator && op.name == "Do") {
                                val prev = toks[k - 1]
                                if (prev is COSName && prev.name == xobjName) xobjDoLeft++
                            }
                        }
                    }
                }
            }

            // 文字：水印读不到，正文还在
            val text = PDDocument.load(out).use {
                com.tom_roush.pdfbox.text.PDFTextStripper().getText(it)
            }.replace(Regex("\\s+"), "")
            val wmGone = !text.contains("WM-INLINE") && !text.contains("XO-MARK")
            val bodyKept = text.contains("BODY-TEXT")

            // 复扫：三类都应为空
            val rescan = com.angler.pdftool.core.watermark.WatermarkScanner.scan(out, mem)
            val clean = rescan.annotations.none { it.subtype == "Watermark" } &&
                rescan.xobjects.none { it.name == xobjName } &&
                rescan.texts.none { it.text.contains("WM-INLINE") }

            val ok = pages == 2 && annotLeft == 0 && xobjDoLeft == 0 && wmGone && bodyKept && clean
            out.delete()
            src.delete()

            val d = StringBuilder()
            d.append("检测${mark(detectOk)} 删除页${r.pagesModified} ")
            d.append("注释${mark(annotLeft == 0)} 对象${mark(xobjDoLeft == 0)} ")
            d.append("文字${mark(wmGone)} 正文${mark(bodyKept)} 复扫${mark(clean)}")
            Item(name, ok, d.toString().trim())
        } catch (e: Throwable) {
            Item(name, false, brief(e))
        }
    }
    private fun checkWatermark(fileAccess: FileAccess, work: File): Item {
        val name = "⑭ 水印（文字 / 平铺 / 指定页）"
        return try {
            val ctx = fileAccess.appContext

            val src = File(work, "wm_src.pdf")
            PDDocument().use { doc ->
                repeat(4) { i ->
                    val page = PDPage(PDRectangle.A4)
                    doc.addPage(page)
                    PDPageContentStream(doc, page).use { cs ->
                        cs.beginText()
                        cs.setFont(PDType1Font.HELVETICA, 14f)
                        cs.newLineAtOffset(60f, 760f)
                        cs.showText("BASE page ${i + 1}")
                        cs.endText()
                    }
                }
                doc.save(src)
            }

            val mem = MemoryProfile.pick(
                totalBytes = 0L,
                scratchDir = fileAccess.scratchDir,
                mode = SettingsStore.memoryMode,
                scratchLimit = SettingsStore.scratchLimit,
            )

            val wmText = "WM-MARK-2026"

            // ---- A：平铺到全部页 ----
            val outAll = File(work, "wm_all.pdf")
            val cfgAll = com.angler.pdftool.core.watermark.WatermarkConfig(
                kind = com.angler.pdftool.core.watermark.WatermarkKind.TEXT,
                text = wmText,
                sizePct = 4.5f,   // 占页高 4.5%（≈38pt）
                alpha = 0.3f,
                rotationDeg = 45f,
                layout = com.angler.pdftool.core.watermark.WatermarkLayout.TILE,
                hGapPt = 240f,
                vGapPt = 200f,
                selection = com.angler.pdftool.core.watermark.PageSelection.All,
            )
            val rAll = com.angler.pdftool.core.watermark.WatermarkEngine
                .apply(ctx, src, outAll, cfgAll, mem)
            if (!rAll.ok) return Item(name, false, "平铺导出失败：${rAll.message}")

            val pagesAll = PDDocument.load(outAll).use { it.numberOfPages }
            val allText = PDDocument.load(outAll).use { PDFTextStripper().getText(it) }
                .replace(Regex("\\s+"), "")
            val allOk = pagesAll == 4 && countOf(allText, wmText) >= 4
            outAll.delete()

            // ---- B：单个 + 只选第 2–3 页 ----
            val outRange = File(work, "wm_range.pdf")
            val cfgRange = cfgAll.copy(
                layout = com.angler.pdftool.core.watermark.WatermarkLayout.SINGLE,
                selection = com.angler.pdftool.core.watermark.PageSelection.Range(2, 3),
            )
            val rRange = com.angler.pdftool.core.watermark.WatermarkEngine
                .apply(ctx, src, outRange, cfgRange, mem)
            if (!rRange.ok) return Item(name, false, "范围导出失败：${rRange.message}")

            val pageTexts = PDDocument.load(outRange).use { doc ->
                (0 until doc.numberOfPages).map { i ->
                    PDFTextStripper().apply {
                        startPage = i + 1
                        endPage = i + 1
                    }.getText(doc).replace(Regex("\\s+"), "")
                }
            }
            val p2 = pageTexts.getOrNull(1)?.contains(wmText) == true
            val p3 = pageTexts.getOrNull(2)?.contains(wmText) == true
            val p1Clean = pageTexts.getOrNull(0)?.contains(wmText) == false
            val p4Clean = pageTexts.getOrNull(3)?.contains(wmText) == false
            val baseKept = pageTexts.all { it.contains("BASE") }
            val rangeOk = p2 && p3 && p1Clean && p4Clean && baseKept
            outRange.delete()
            src.delete()

            val d = StringBuilder()
            d.append("平铺全页${mark(allOk)} 指定页${mark(rangeOk)}")
            if (!rangeOk) {
                d.append("（p1=${pageTexts.getOrNull(0)?.contains(wmText)} p2=$p2 p3=$p3 p4=${pageTexts.getOrNull(3)?.contains(wmText)} 正文${mark(baseKept)}）")
            }
            Item(name, allOk && rangeOk, d.toString().trim())
        } catch (e: Throwable) {
            Item(name, false, brief(e))
        }
    }

    private fun countOf(s: String, sub: String): Int {
        var n = 0
        var i = s.indexOf(sub)
        while (i >= 0) {
            n++
            i = s.indexOf(sub, i + sub.length)
        }
        return n
    }
    private fun checkInsertIntoPdf(fileAccess: FileAccess, work: File): Item {
        val name = "⑬ 插入到已有 PDF（原页保真 + 混合尺寸）"
        return try {
            val ctx = fileAccess.appContext

            // 造 2 页原 PDF（A5，带 ORIGINAL-n 标记）
            val srcFile = File(work, "wb_insert_src.pdf")
            PDDocument().use { doc ->
                repeat(2) { p ->
                    val page = PDPage(PDRectangle(419.53f, 595.28f))
                    doc.addPage(page)
                    PDPageContentStream(doc, page).use { cs ->
                        cs.beginText()
                        cs.setFont(PDType1Font.HELVETICA, 16f)
                        cs.newLineAtOffset(50f, 500f)
                        cs.showText("ORIGINAL-${p + 1}")
                        cs.endText()
                    }
                }
                doc.save(srcFile)
            }

            // 在最前面插 2 页白板（A4），第 1 个白板页加文字
            val sizes = listOf(
                com.angler.pdftool.core.whiteboard.WbInsertPlan.PageSizePtChoice(419.53f, 595.28f),
                com.angler.pdftool.core.whiteboard.WbInsertPlan.PageSizePtChoice(419.53f, 595.28f),
            )
            var doc = com.angler.pdftool.core.whiteboard.WbInsertPlan.build(
                sourceFile = srcFile,
                sourceUri = "",
                pageSizes = sizes,
                config = com.angler.pdftool.core.whiteboard.WbInsertPlan.Config(
                    insertAfterPage = 0,
                    blankCount = 2,
                    blankWidthPt = 595.28f,
                    blankHeightPt = 841.89f,
                ),
            )
            val blankIdx = doc.pages.indexOfFirst { it.kind == com.angler.pdftool.core.whiteboard.PageKind.BLANK }
            val textBox = com.angler.pdftool.core.whiteboard.TextBox(
                xPt = 50f, yPt = 50f, wPt = 420f, hPt = 60f,
                text = "插入页文字",
                runs = listOf(
                    com.angler.pdftool.core.whiteboard.StyleRun(
                        0, 5,
                        com.angler.pdftool.core.whiteboard.RunStyle(FontProvider.Family.SANS, 400, 18f),
                    ),
                ),
            )
            doc = doc.copy(
                pages = doc.pages.mapIndexed { i, pg ->
                    if (i == blankIdx) pg.copy(texts = pg.texts + textBox) else pg
                },
            )

            val out = File(work, "wb_insert_out.pdf")
            val mem = MemoryProfile.pick(
                totalBytes = 0L,
                scratchDir = fileAccess.scratchDir,
                mode = SettingsStore.memoryMode,
                scratchLimit = SettingsStore.scratchLimit,
            )
            val r = com.angler.pdftool.core.whiteboard.WhiteboardExporter.export(ctx, doc, out, mem)
            if (!r.ok) return Item(name, false, r.message ?: "导出失败")

            var ok = true
            val d = StringBuilder()

            // ① 页数
            val n = PDDocument.load(out).use { it.numberOfPages }
            val pageOk = n == 4
            if (!pageOk) ok = false
            d.append("页数4${mark(pageOk)} ")

            // ② 尺寸：前 2 页白板 A4，后 2 页原页 A5
            val sizeOk = PDDocument.load(out).use { dd ->
                val w0 = dd.getPage(0).mediaBox.width
                val h1 = dd.getPage(1).mediaBox.height
                val w2 = dd.getPage(2).mediaBox.width
                kotlin.math.abs(w0 - 595.28f) < 1f &&
                    kotlin.math.abs(h1 - 841.89f) < 1f &&
                    kotlin.math.abs(w2 - 419.53f) < 1f
            }
            if (!sizeOk) ok = false
            d.append("混合尺寸${mark(sizeOk)} ")

            // ③ 原页文字保真
            val text = PDDocument.load(out).use { PDFTextStripper().getText(it) }
                .replace(Regex("\\s+"), "")
            val origOk = text.contains("ORIGINAL-1") && text.contains("ORIGINAL-2")
            if (!origOk) ok = false
            d.append("原页保真${mark(origOk)} ")

            // ④ 白板页文字
            val blankOk = text.contains("插入页文字")
            if (!blankOk) ok = false
            d.append("白板页${mark(blankOk)}")

            out.delete()
            srcFile.delete()
            Item(name, ok, d.toString().trim())
        } catch (e: Throwable) {
            Item(name, false, brief(e))
        }
    }
    private fun checkWhiteboard(fileAccess: FileAccess, work: File): Item {
        val name = "⑫ 白板导出（中文/富文本/图片/多页混合尺寸）"
        return try {
            val ctx = fileAccess.appContext

            // 造一张小图
            val imgFile = File(work, "wb_img.png")
            java.io.FileOutputStream(imgFile).use { o ->
                val bmp = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(0xFF00A0FF.toInt())
                bmp.compress(Bitmap.CompressFormat.PNG, 100, o)
                bmp.recycle()
            }

            val page = WbPage(
                widthPt = 595.28f,
                heightPt = 841.89f,
                texts = listOf(
                    com.angler.pdftool.core.whiteboard.TextBox(
                        xPt = 50f, yPt = 50f, wPt = 480f, hPt = 80f,
                        text = "白板中文测试 ABC",
                        runs = listOf(
                            com.angler.pdftool.core.whiteboard.StyleRun(
                                0, 9,
                                com.angler.pdftool.core.whiteboard.RunStyle(
                                    FontProvider.Family.SANS, 400, 18f,
                                ),
                            ),
                        ),
                    ),
                    com.angler.pdftool.core.whiteboard.TextBox(
                        xPt = 50f, yPt = 160f, wPt = 480f, hPt = 80f,
                        text = "宋体加粗斜体",
                        runs = listOf(
                            com.angler.pdftool.core.whiteboard.StyleRun(
                                0, 6,
                                com.angler.pdftool.core.whiteboard.RunStyle(
                                    FontProvider.Family.SERIF, 700, 18f,
                                ),
                            ),
                        ),
                        italic = true,
                    ),
                    // 富文本：前四个字 24pt 红色加粗，后两个 12pt 黑色常规
                    com.angler.pdftool.core.whiteboard.TextBox(
                        xPt = 50f, yPt = 270f, wPt = 480f, hPt = 90f,
                        text = "混合样式文字",
                        runs = listOf(
                            com.angler.pdftool.core.whiteboard.StyleRun(
                                0, 4,
                                com.angler.pdftool.core.whiteboard.RunStyle(
                                    FontProvider.Family.SANS, 700, 24f, 0xFFE53935.toInt(),
                                ),
                            ),
                            com.angler.pdftool.core.whiteboard.StyleRun(
                                4, 6,
                                com.angler.pdftool.core.whiteboard.RunStyle(
                                    FontProvider.Family.SANS, 400, 12f, 0xFF000000.toInt(),
                                ),
                            ),
                        ),
                    ),
                ),
                images = listOf(
                    com.angler.pdftool.core.whiteboard.ImageItem(
                        source = imgFile, cx = 0.5f, cy = 0.6f,
                        wNorm = 0.3f, hNorm = 0.2f,
                    )
                ),
            )
            // 第二页：A5（验证多页 + 混合尺寸）
            val page2 = WbPage(
                widthPt = 419.53f,
                heightPt = 595.28f,
                texts = listOf(
                    com.angler.pdftool.core.whiteboard.TextBox(
                        xPt = 40f, yPt = 60f, wPt = 340f, hPt = 60f,
                        text = "第二页A5文字",
                        runs = listOf(
                            com.angler.pdftool.core.whiteboard.StyleRun(
                                0, 7,
                                com.angler.pdftool.core.whiteboard.RunStyle(
                                    FontProvider.Family.SANS, 400, 16f,
                                ),
                            ),
                        ),
                    ),
                ),
            )
            val doc = com.angler.pdftool.core.whiteboard.WhiteboardDocument(
                pages = listOf(page, page2),
                currentIndex = 0,
            )

            val out = File(work, "wb_out.pdf")
            val mem = MemoryProfile.pick(
                totalBytes = 0L,
                scratchDir = fileAccess.scratchDir,
                mode = SettingsStore.memoryMode,
                scratchLimit = SettingsStore.scratchLimit,
            )
            val r = com.angler.pdftool.core.whiteboard.WhiteboardExporter
                .export(ctx, doc, out, mem)
            if (!r.ok) return Item(name, false, r.message ?: "导出失败")

            var ok = true
            val d = StringBuilder()

            // ① 读回文字
            val text = PDDocument.load(out).use {
                com.tom_roush.pdfbox.text.PDFTextStripper().getText(it)
            }
            // 抽取文本可能带换行/空格，先压平再比对
            val flat = text.replace(Regex("\\s+"), "")
            val t1 = flat.contains("白板中文测试")
            val t2 = flat.contains("宋体加粗斜体")
            val t3 = flat.contains("混合样式文字")
            if (!(t1 && t2 && t3)) ok = false
            d.append("中文${mark(t1 && t2)} 富文本${mark(t3)} ")

            // ② 页数 + 每页尺寸（混合尺寸导出）
            val (pagesOk, sizeOk) = PDDocument.load(out).use { doc2 ->
                val n = doc2.numberOfPages
                val b0 = doc2.getPage(0).mediaBox
                val a4 = kotlin.math.abs(b0.width - 595.28f) < 1f &&
                    kotlin.math.abs(b0.height - 841.89f) < 1f
                val a5 = if (n >= 2) {
                    val b1 = doc2.getPage(1).mediaBox
                    kotlin.math.abs(b1.width - 419.53f) < 1f &&
                        kotlin.math.abs(b1.height - 595.28f) < 1f
                } else false
                (n == 2) to (a4 && a5)
            }
            if (!sizeOk) ok = false
            if (!pagesOk) ok = false
            d.append("页数2${mark(pagesOk)} 混合尺寸${mark(sizeOk)} ")

            // ②b 第二页文字能读回（验证每页内容独立）
            val page2Text = PDDocument.load(out).use { doc2 ->
                com.tom_roush.pdfbox.text.PDFTextStripper().apply {
                    startPage = 2
                    endPage = 2
                }.getText(doc2).replace(Regex("\\s+"), "")
            }
            val p2Ok = page2Text.contains("第二页A5文字") && !page2Text.contains("白板中文测试")
            if (!p2Ok) ok = false
            d.append("分页${mark(p2Ok)} ")

            // ③ 字体嵌入次数（2 种字体 → 最多 2 次，不应随文字框数量膨胀）
            val raw = out.readBytes()
            val embedded = Regex("/FontFile2")
                .findAll(String(raw, Charsets.ISO_8859_1)).count()
            val fontOk = embedded in 1..3   // 3 种：黑400/黑700/宋700
            if (!fontOk) ok = false
            d.append("字体${embedded}次${mark(fontOk)} ")

            // ④ 图片
            val imgOk = String(raw, Charsets.ISO_8859_1).contains("/Subtype /Image")
            if (!imgOk) ok = false
            d.append("图片${mark(imgOk)}")

            out.delete()
            imgFile.delete()
            Item(name, ok, d.toString().trim())
        } catch (e: Throwable) {
            Item(name, false, brief(e))
        }
    }

    /**
     * 地基 11：字体加载与中文导出。
     *
     * 覆盖白板功能的地基：
     * ① 系统 TTC 是否可用（黑/宋）
     * ② 5 个 (字体族, 字重) 组合能否加载
     * ③ 中文写入 → 保存 → PDFTextStripper 读回，文字一致
     * ④ 字体只被嵌入一次（不是每个文字框都嵌一份）
     * ⑤ 内置字体缺字时能否兜底（换系统字体或 □）
     */
    private fun checkFonts(fileAccess: FileAccess, work: File): Item {
        val name = "⑪ 字体加载与中文导出"
        return try {
            val ctx = fileAccess.appContext
            var ok = true
            val d = StringBuilder()

            // ---------- ① 系统字体 ----------
            val sysSans = FontProvider.hasSystemFont(FontProvider.Family.SANS)
            val sysSerif = FontProvider.hasSystemFont(FontProvider.Family.SERIF)
            d.append("系统黑${mark(sysSans)}宋${mark(sysSerif)} ")

            // ---------- ②③ 写入中文并保存 ----------
            val sample = "白板功能测试 中文渲染 ABC 123"
            val pdf = File(work, "font_test.pdf")
            var combos = 0
            var loaded = 0

            PDDocument().use { doc ->
                val page = PDPage(PDRectangle.A4)
                doc.addPage(page)
                val session = FontProvider.Session(ctx)
                try {
                    PDPageContentStream(doc, page).use { cs ->
                        var y = 800f
                        for (family in FontProvider.Family.entries) {
                            for (w in FontProvider.weightsOf(family)) {
                                combos++
                                val font = session.font(doc, family, w)
                                loaded++
                                cs.beginText()
                                cs.setFont(font, 12f)
                                cs.newLineAtOffset(50f, y)
                                cs.showText(sample)
                                cs.endText()
                                y -= 40f
                            }
                        }
                    }
                    doc.save(pdf)     // ← 必须在 session.close() 之前
                } finally {
                    session.close()
                }
            }
            d.append("${loaded}/${combos}种${mark(loaded == combos)} ")

            // ---------- ③ 读回文字 ----------
            val readBack = PDDocument.load(pdf).use { doc ->
                com.tom_roush.pdfbox.text.PDFTextStripper().getText(doc)
            }
            val hits = Regex("白板功能测试").findAll(readBack).count()
            val textOk = hits == combos
            if (!textOk) ok = false
            d.append("读回${mark(textOk)}($hits/$combos) ")

            // ---------- ④ 字体嵌入次数 ----------
            val raw = pdf.readBytes()
            val embedded = Regex("/FontFile2").findAll(String(raw, Charsets.ISO_8859_1)).count()
            val embedOk = embedded in 1..combos
            if (!embedOk) ok = false
            d.append("嵌入${embedded}次${mark(embedOk)} ")

            val rare = "龘"
            val rareText = "正常" + rare + "字符"
            val runs = PDDocument().use { doc ->
                val session = FontProvider.Session(ctx)
                try {
                    FontProvider.runsFor(
                        session, doc,
                        FontProvider.Family.SANS, 700,
                        rareText,
                    )
                } finally {
                    session.close()
                }
            }
            val joined = runs.joinToString("") { it.text }
            // 不崩、非空，且要么保留原字（系统补齐）要么替换成 □
            val fallbackOk = runs.isNotEmpty() && joined.isNotEmpty() &&
                (joined.contains(rare) || joined.contains('□'))
            if (!fallbackOk) ok = false
            d.append("缺字兜底${mark(fallbackOk)}(${runs.size}段)")
            pdf.delete()
            Item(name, ok, d.toString().trim())
        } catch (e: Throwable) {
            Item(name, false, brief(e))
        }
    }

    /**
     * 地基 10：加密 / 解密往返。
     *
     * 造一个普通 PDF → 加密 → 验证（空密码打不开、正确密码能开）→ 解密 → 验证（免密可开且不再加密）。
     * 另外测「仅权限密码」场景能否正确读出受限项。
     */
    private fun checkSecurity(fileAccess: FileAccess, work: File): Item {
        val name = "⑩ 加密 / 解密往返"
        return try {
            val src = File(work, "sec_src.pdf")
            PDDocument().use { doc ->
                doc.addPage(PDPage(PDRectangle.A4))
                doc.addPage(PDPage(PDRectangle.A4))
                doc.save(src)
            }
            val mem = MemoryProfile.pick(
                totalBytes = src.length(),
                scratchDir = fileAccess.scratchDir,
                mode = SettingsStore.memoryMode,
                scratchLimit = SettingsStore.scratchLimit,
            )
            var allOk = true
            val d = StringBuilder()

            // ---------- AES-128 往返 ----------
            val enc128 = File(work, "sec_enc128.pdf")
            val r1 = PdfSecurity.encrypt(
                source = src, output = enc128,
                ownerPassword = "owner123", userPassword = "open123",
                allowed = PdfSecurity.Allow.entries.toSet(),
                keyLength = 128, memory = mem,
            )
            if (!r1.ok) {
                allOk = false
                d.append("加密失败:${r1.message} ")
            } else {
                val noPwdFails = runCatching { PDDocument.load(enc128).use { } }.isFailure
                val withPwdOk = runCatching { PDDocument.load(enc128, "open123").use { } }.isSuccess
                val encOk = noPwdFails && withPwdOk
                if (!encOk) allOk = false
                d.append("AES-128${mark(encOk)} ")

                val dec = File(work, "sec_dec.pdf")
                val r2 = PdfSecurity.decrypt(enc128, "open123", dec, mem)
                val decOk = r2.ok && runCatching {
                    PDDocument.load(dec).use { if (it.isEncrypted) error("仍然加密") }
                }.isSuccess
                if (!decOk) allOk = false
                d.append("解密${mark(decOk)} ")
                dec.delete()
            }
            enc128.delete()

            // ---------- 仅权限密码：应能读出受限项 ----------
            val encOwner = File(work, "sec_owner.pdf")
            val r3 = PdfSecurity.encrypt(
                source = src, output = encOwner,
                ownerPassword = "owner123", userPassword = "",
                allowed = setOf(PdfSecurity.Allow.COPY),
                keyLength = 128, memory = mem,
            )
            if (!r3.ok) {
                allOk = false
                d.append("权限加密失败 ")
            } else {
                val insp = PdfSecurity.inspect(encOwner, mem)
                val ok = insp is PdfSecurity.Inspect.Restricted && insp.limits.isNotEmpty()
                if (!ok) allOk = false
                if (insp is PdfSecurity.Inspect.Restricted) {
                    d.append("受限项${mark(ok)}(${insp.limits.size}项) ")
                } else {
                    d.append("受限项${mark(ok)}(${insp.javaClass.simpleName}) ")
                }
            }
            encOwner.delete()

            // ---------- AES-256（环境支持情况，仅记录不判失败）----------
            val enc256 = File(work, "sec_enc256.pdf")
            val ok256 = runCatching {
                val r = PdfSecurity.encrypt(
                    source = src, output = enc256,
                    ownerPassword = "owner123", userPassword = "open123",
                    allowed = PdfSecurity.Allow.entries.toSet(),
                    keyLength = 256, memory = mem,
                )
                r.ok && PDDocument.load(enc256, "open123").use { true }
            }.getOrDefault(false)
            d.append("AES-256${mark(ok256)}")
            enc256.delete()

            src.delete()
            Item(name, allOk, d.toString().trim())
        } catch (e: Throwable) {
            Item(name, false, brief(e))
        }
    }

    /**
     * 地基 9：涂鸦导出的坐标正确性（含 /Rotate 旋转页）。
     *
     * 做法：在页面「顶部」画红线、「底部」画蓝线，导出后用 PdfRenderer 渲染，
     * 采样对应像素验证颜色。这能直接抓出 y 轴翻转错、旋转矩阵错这两类 bug。
     */
    private fun checkInkExport(fileAccess: FileAccess, work: File): Item {
        val name = "⑨ 涂鸦导出坐标（含旋转页）"
        return try {
            val src = File(work, "ink_src.pdf")
            PDDocument().use { doc ->
                doc.addPage(PDPage(PDRectangle.A4))            // P1 普通页：笔画
                val rotated = PDPage(PDRectangle.A4)
                rotated.rotation = 90
                doc.addPage(rotated)                            // P2 旋转页：笔画
                doc.addPage(PDPage(PDRectangle.A4))             // P3 贴图不旋转
                doc.addPage(PDPage(PDRectangle.A4))             // P4 贴图旋转 90°
                // P5 红底页：验证贴图透明部分能否透出底色
                val redPage = PDPage(PDRectangle.A4)
                doc.addPage(redPage)
                PDPageContentStream(doc, redPage).use { cs ->
                    cs.setNonStrokingColor(255, 0, 0)
                    cs.addRect(0f, 0f, PDRectangle.A4.width, PDRectangle.A4.height)
                    cs.fill()
                }
                doc.save(src)
            }

            val red = 0xFFFF0000.toInt()
            val blue = 0xFF0000FF.toInt()
            val yellow = 0xFFFFEB3B.toInt()
            val ink = PageInk(
                strokes = mutableListOf(
                    InkStroke(listOf(NormPoint(0.05f, 0.08f), NormPoint(0.95f, 0.08f)), red, 0.02f, InkTool.PEN),
                    InkStroke(listOf(NormPoint(0.05f, 0.92f), NormPoint(0.95f, 0.92f)), blue, 0.02f, InkTool.PEN),
                    // 荧光笔：alpha 0.35，走 ExtGState 透明度路径
                    InkStroke(listOf(NormPoint(0.05f, 0.5f), NormPoint(0.95f, 0.5f)), yellow, 0.03f, InkTool.HIGHLIGHTER),
                )
            )
            // 纯色方块做贴图，方便采样验证
            val stickerFile = File(work, "ink_sticker.png")
            java.io.FileOutputStream(stickerFile).use { o ->
                val bmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(0xFF00C853.toInt())   // 绿色
                bmp.compress(Bitmap.CompressFormat.PNG, 100, o)
                bmp.recycle()
            }

            // 横向细条 + 旋转 90°：旋转后在 (0.5, 0.25) 处应由白变绿
            // 左半全透明、右半不透明蓝 —— 贴到红底页上验证透明
            val alphaSticker = File(work, "ink_alpha.png")
            java.io.FileOutputStream(alphaSticker).use { o ->
                val bmp = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
                val c = android.graphics.Canvas(bmp)
                c.drawColor(0x00000000)
                val pt = android.graphics.Paint().apply { color = 0xFF0000FF.toInt() }
                c.drawRect(50f, 0f, 100f, 100f, pt)
                bmp.compress(Bitmap.CompressFormat.PNG, 100, o)
                bmp.recycle()
            }

            val pages = mapOf(
                0 to ink,
                1 to ink,
                2 to PageInk(stickers = mutableListOf(Sticker(stickerFile, 0.5f, 0.5f, 0.8f, 0.08f, 0f))),
                3 to PageInk(stickers = mutableListOf(Sticker(stickerFile, 0.5f, 0.5f, 0.8f, 0.08f, 90f))),
                // 正方形贴图：wNorm 0.5，hNorm 需乘页面宽高比才不变形
                4 to PageInk(
                    stickers = mutableListOf(
                        Sticker(alphaSticker, 0.5f, 0.5f, 0.5f, 0.5f * (595f / 842f), 0f)
                    )
                ),
            )

            val out = File(work, "ink_out.pdf")
            val mem = MemoryProfile.pick(
                totalBytes = src.length(),
                scratchDir = fileAccess.scratchDir,
                mode = SettingsStore.memoryMode,
                scratchLimit = SettingsStore.scratchLimit,
            )
            val r = InkExporter.export(src, pages, out, mem)
            if (!r.ok) return Item(name, false, r.message ?: "导出失败")

            var okAll = true
            val details = StringBuilder()
            for (pageIndex in 0..1) {
                val bmp = renderPageForSample(out, pageIndex) ?: run {
                    okAll = false
                    details.append("P${pageIndex + 1}:渲染失败 ")
                    null
                } ?: continue

                val top = bmp.getPixel(bmp.width / 2, (bmp.height * 0.08f).toInt())
                val bottom = bmp.getPixel(bmp.width / 2, (bmp.height * 0.92f).toInt())
                val center = bmp.getPixel(bmp.width / 2, bmp.height / 2)

                val topOk = isReddish(top)
                val bottomOk = isBluish(bottom)
                // 中线是半透明荧光笔：在白色纸上应渲染成浅黄（不是纯白，也不是纯黄）
                val centerOk = isPaleYellow(center)
                if (!(topOk && bottomOk && centerOk)) okAll = false

                val tag = if (pageIndex == 1) "旋转90°" else "普通"
                details.append("P${pageIndex + 1}($tag) 顶${mark(topOk)}底${mark(bottomOk)}荧光${mark(centerOk)} ")
                bmp.recycle()
            }
            // ---- 贴图旋转验证 ----
            val sp0 = renderPageForSample(out, 2)
            val sp90 = renderPageForSample(out, 3)
            if (sp0 != null && sp90 != null) {
                val c0 = sp0.getPixel(sp0.width / 2, sp0.height / 2)
                val c90 = sp90.getPixel(sp90.width / 2, sp90.height / 2)
                val q0 = sp0.getPixel(sp0.width / 2, (sp0.height * 0.25f).toInt())
                val q90 = sp90.getPixel(sp90.width / 2, (sp90.height * 0.25f).toInt())

                // 不旋转：中心绿、上方白（细条只占中线附近）
                val ok0 = isGreenish(c0) && !isGreenish(q0)
                // 旋转 90°：细条变竖条，上方也应变绿
                val ok90 = isGreenish(c90) && isGreenish(q90)
                if (!(ok0 && ok90)) okAll = false
                details.append(
                    "贴图${mark(ok0)}旋转90°${mark(ok90)}" +
                        "[c0=${hex(c0)} q0=${hex(q0)} c90=${hex(c90)} q90=${hex(q90)}] "
                )
                sp0.recycle()
                sp90.recycle()
            } else {
                okAll = false
                details.append("贴图采样失败 ")
            }

            // ---- 贴图透明验证：左半透明应透出红底，右半不透明应为蓝 ----
            val tp = renderPageForSample(out, 4)
            if (tp != null) {
                val left = tp.getPixel((tp.width * 0.35f).toInt(), tp.height / 2)
                val right = tp.getPixel((tp.width * 0.65f).toInt(), tp.height / 2)
                val alphaOk = isReddish(left) && isBlueish(right)
                if (!alphaOk) okAll = false
                details.append("透明${mark(alphaOk)}[左=${hex(left)} 右=${hex(right)}] ")
                tp.recycle()
            } else {
                okAll = false
                details.append("透明采样失败 ")
            }

            out.delete()
            src.delete()
            stickerFile.delete()
            alphaSticker.delete()


            Item(name, okAll, details.toString().trim())
        } catch (e: Throwable) {
            Item(name, false, brief(e))
        }
    }

    private fun renderPageForSample(pdf: File, pageIndex: Int): Bitmap? = runCatching {
        val pfd = android.os.ParcelFileDescriptor.open(pdf, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
        android.graphics.pdf.PdfRenderer(pfd).use { renderer ->
            renderer.openPage(pageIndex).use { page ->
                val scale = 600f / maxOf(page.width, page.height)
                val w = (page.width * scale).toInt().coerceAtLeast(1)
                val h = (page.height * scale).toInt().coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(android.graphics.Color.WHITE)
                page.render(bmp, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bmp
            }
        }.also { pfd.close() }
    }.getOrNull()

    private fun isReddish(c: Int): Boolean =
        android.graphics.Color.red(c) > 140 &&
            android.graphics.Color.green(c) < 110 &&
            android.graphics.Color.blue(c) < 110

    /** 半透明荧光笔落在白纸上：R/G 高、B 明显偏低，但 R/G 不是纯黄那种饱和 */
    private fun isPaleYellow(c: Int): Boolean {
        val r = android.graphics.Color.red(c)
        val g = android.graphics.Color.green(c)
        val b = android.graphics.Color.blue(c)
        return r > 225 && g > 215 && b in 140..245 && (r - b) > 20
    }

    private fun hex(c: Int): String = String.format("%06X", c and 0xFFFFFF)

    private fun isBlueish(c: Int): Boolean =
        android.graphics.Color.blue(c) > 150 &&
            android.graphics.Color.red(c) < 110 &&
            android.graphics.Color.green(c) < 110

    private fun isGreenish(c: Int): Boolean =
        android.graphics.Color.green(c) > 140 &&
            android.graphics.Color.red(c) < 120 &&
            android.graphics.Color.blue(c) < 140

    private fun isBluish(c: Int): Boolean =
        android.graphics.Color.blue(c) > 140 &&
            android.graphics.Color.red(c) < 110 &&
            android.graphics.Color.green(c) < 130
    /**
     * 地基 8：检查点中断后续传。
     *
     * 模拟：3 个文件各 4 页（共 12 页），处理到 8 页时中断并保存检查点，
     * 之后从检查点续传，最终应得到完整的 12 页，且检查点被清理。
     */
    private fun checkCheckpoint(fileAccess: FileAccess, work: File): Item {
        val name = "⑧ 检查点中断后续传"
        return try {
            val store = CheckpointStore(fileAccess)
            val srcs = (1..3).map { i ->
                File(work, "cp_src_$i.pdf").also { makeMarkedPdf(it, pages = 4, marker = "CP$i") }
            }
            val pages = srcs.flatMap { f -> (0 until 4).map { PageRef(f, it, f.name) } }
            val strategy = SizeStrategy()
            val sig = store.signatureOf(pages, strategy)

            // 1) 开一个会话
            val session = store.begin(pages, strategy)

            // 2) 只处理前 8 页（模拟中途被杀），把结果存成检查点
            val partialSrc = File(work, "cp_partial_src.pdf")
            val r1 = PageMerger(fileAccess).merge(pages.take(8), strategy, partialSrc)
            if (!r1.ok) return Item(name, false, "生成中间结果失败: ${r1.message}")
            val saved = PDDocument.load(partialSrc).use { doc ->
                store.save(session, doc, importedCount = 8, nextIndex = 8)
            }
            if (!saved) return Item(name, false, "保存检查点失败")

            // 3) 找回来
            val found = store.findPending(sig)
                ?: return Item(name, false, "findPending 没找回检查点")

            // 4) 续传
            val out = File(work, "cp_out.pdf")
            val r2 = PageMerger(fileAccess).merge(
                pages = pages,
                strategy = strategy,
                output = out,
                resumeFrom = found.partialFile,
                startIndex = found.manifest.nextIndex,
            )
            val outPages = pageSizesOf(out).size

            // 5) 完成后清理
            store.complete(found)
            val gone = store.findPending(sig) == null

            listOf(partialSrc, out).forEach { runCatching { it.delete() } }
            srcs.forEach { runCatching { it.delete() } }

            val ok = r2.ok && outPages == 12 && gone
            Item(
                name, ok,
                "断点 8/12 → 续传后 $outPages 页 ${mark(ok)}｜检查点清理${mark(gone)}",
            )
        } catch (e: Throwable) {
            Item(name, false, brief(e))
        }
    }
    /**
     * 地基 7：覆盖中断的 journal 恢复。
     *
     * 场景 A：原文件已被截断（模拟写入中途被杀）→ 必须从备份恢复
     * 场景 B：原文件完好（写入其实成功了）→ 只清 journal，**不能**回滚成旧备份
     */
    private fun checkJournalRecovery(fileAccess: FileAccess, work: File): Item {
        val name = "⑦ 覆盖中断的 journal 恢复"
        return try {
            val ctx = fileAccess.appContext

            // ---------- 场景 A：文件损坏，应恢复 ----------
            val targetA = File(work, "journal_A.pdf")
            val backupA = File(work, "journal_A_backup.pdf")
            makeMarkedPdf(targetA, pages = 3, marker = "RECOVER")
            backupA.writeBytes(targetA.readBytes())
            targetA.writeBytes(ByteArray(0))                       // 截断成 0 字节

            OverwriteJournal.begin(ctx, Uri.fromFile(targetA), backupA, expectedPages = 3)
            val msgA = OverwriteJournal.recoverIfNeeded(ctx)
            val pagesA = runCatching { PDDocument.load(targetA).use { it.numberOfPages } }.getOrNull()
            val goneA = !OverwriteJournal.hasPending(ctx)

            // ---------- 场景 B：文件完好，不该回滚 ----------
            val targetB = File(work, "journal_B.pdf")
            val backupB = File(work, "journal_B_backup.pdf")
            makeMarkedPdf(targetB, pages = 5, marker = "KEEP")
            makeMarkedPdf(backupB, pages = 2, marker = "OLD")      // 旧备份只有 2 页
            OverwriteJournal.begin(ctx, Uri.fromFile(targetB), backupB, expectedPages = 5)
            val msgB = OverwriteJournal.recoverIfNeeded(ctx)
            val pagesB = runCatching { PDDocument.load(targetB).use { it.numberOfPages } }.getOrNull()
            val goneB = !OverwriteJournal.hasPending(ctx)

            val okA = (pagesA == 3) && goneA && (msgA != null)
            val okB = (pagesB == 5) && goneB && (msgB != null)      // 仍是 5 页 = 没被误回滚

            listOf(targetA, backupA, targetB, backupB).forEach { runCatching { it.delete() } }

            Item(
                name, okA && okB,
                "损坏→恢复 3页${mark(okA)}｜完好→不回滚 5页${mark(okB)}",
            )
        } catch (e: Throwable) {
            Item(name, false, brief(e))
        }
    }

    private fun makeSolidPng(file: File, w: Int, h: Int, color: Int) {        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }

    private fun pageSizesOf(file: File): List<Pair<Float, Float>> {
        if (!file.exists()) return emptyList()
        return runCatching {
            PDDocument.load(file).use { doc ->
                doc.pages.map { p ->
                    val b = p.cropBox ?: PDRectangle.A4
                    b.width to b.height
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun makeSizedPdf(file: File, size: PDRectangle, pages: Int, marker: String) {
        PDDocument().use { doc ->
            repeat(pages) { p ->
                val page = PDPage(size)
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 18f)
                    cs.newLineAtOffset(50f, 50f)
                    cs.showText("$marker-${p + 1}")
                    cs.endText()
                }
            }
            doc.save(file)
        }
    }

    fun recompressContents(doc: PDDocument): Int {
        var count = 0
        for (page in doc.pages) {
            for (stream in contentStreams(page)) {
                if (hasFilter(stream)) continue
                try {
                    val raw = stream.createInputStream().use { it.readBytes() }
                    stream.setFilters(com.tom_roush.pdfbox.cos.COSName.FLATE_DECODE)
                    stream.createOutputStream().use { it.write(raw) }
                    count++
                } catch (_: Throwable) {
                }
            }
        }
        return count
    }

    private fun countUnfilteredContentStreams(doc: PDDocument): Int =
        doc.pages.sumOf { page -> contentStreams(page).count { !hasFilter(it) } }

    private fun contentStreams(page: PDPage): List<com.tom_roush.pdfbox.cos.COSStream> {
        val contents = page.cosObject.getDictionaryObject(com.tom_roush.pdfbox.cos.COSName.CONTENTS)
            ?: return emptyList()
        return when (contents) {
            is com.tom_roush.pdfbox.cos.COSArray ->
                (0 until contents.size()).mapNotNull {
                    contents.getObject(it) as? com.tom_roush.pdfbox.cos.COSStream
                }
            is com.tom_roush.pdfbox.cos.COSStream -> listOf(contents)
            else -> emptyList()
        }
    }

    private fun hasFilter(stream: com.tom_roush.pdfbox.cos.COSStream): Boolean =
        when (val f = stream.filters) {
            null -> false
            is com.tom_roush.pdfbox.cos.COSArray -> f.size() > 0
            else -> true
        }

    private fun makeMarkedPdf(file: File, pages: Int, marker: String, compress: Boolean = true) {
        PDDocument().use { doc ->
            repeat(pages) { p ->
                val page = PDPage(PDRectangle.A4)
                doc.addPage(page)
                PDPageContentStream(doc, page, compress, true).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 14f)
                    cs.newLineAtOffset(60f, 760f)
                    cs.showText("$marker page ${p + 1}")
                    cs.endText()
                }
            }
            doc.save(file)
        }
    }

    /** 生成噪声图片 PDF —— 噪声几乎不可压缩，体积≈内存，最能反映真实扫描件 */
    private fun makeNoisePdf(file: File, pages: Int, edge: Int) {
        val rnd = Random(7)
        PDDocument().use { doc ->
            repeat(pages) {
                val bmp = Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888)
                val px = IntArray(edge * edge)
                for (i in px.indices) {
                    val v = rnd.nextInt(256)
                    px[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                }
                bmp.setPixels(px, 0, edge, 0, 0, edge, edge)

                val img = LosslessFactory.createFromImage(doc, bmp)
                bmp.recycle()

                val page = PDPage(PDRectangle.A4)
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.drawImage(img, 40f, 200f, 515f, 515f)
                }
            }
            doc.save(file)
        }
    }

    /** PSS 采样器：每 40ms 采一次，记录峰值 */
    private class PssSampler : Thread() {
        @Volatile private var running = true
        private var base = 0
        private var peak = 0

        override fun run() {
            base = pssMb()
            peak = base
            while (running) {
                val v = pssMb()
                if (v > peak) peak = v
                try {
                    Thread.sleep(40)
                } catch (_: InterruptedException) {
                }
            }
        }

        fun finish() {
            running = false
            try {
                join(500)
            } catch (_: InterruptedException) {
            }
        }

        fun peakMinusBase(): Int = (peak - base).coerceAtLeast(0)
    }

    private fun pssMb(): Int = runCatching { (Debug.getPss() / 1024L).toInt() }.getOrDefault(0)

    /** 简短异常描述：类型 + 消息 + 首个业务栈帧 */
    private fun brief(e: Throwable): String {
        val frame = e.stackTrace.firstOrNull {
            it.className.startsWith("com.angler") || it.className.contains("pdfbox")
        }
        val loc = frame?.let { " @${it.className.substringAfterLast('.')}:${it.lineNumber}" } ?: ""
        return "${e.javaClass.simpleName}: ${e.message}$loc"
    }

    private fun fmt(bytes: Long): String = when {
        bytes >= MB -> String.format("%.1f MB", bytes / MB.toDouble())
        bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
