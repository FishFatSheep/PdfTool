package com.angler.pdftool.ui.watermark

import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.angler.pdftool.R
import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.core.pdf.MemoryProfile
import com.angler.pdftool.ui.common.PdfPasswordDialogs
import com.angler.pdftool.core.pdf.PdfOpen
import com.angler.pdftool.core.pdf.PdfError
import com.angler.pdftool.core.settings.SettingsStore
import com.angler.pdftool.core.watermark.PageSelection
import com.angler.pdftool.core.watermark.WatermarkRemover
import com.angler.pdftool.core.watermark.WatermarkScanner
import com.angler.pdftool.databinding.ActivityWatermarkRemoveBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 去水印：扫描 PDF 里的可删除水印（注释 / 对象 / 文字），勾选后另存。
 */
class WatermarkRemoveActivity : AppCompatActivity() {

    private lateinit var b: ActivityWatermarkRemoveBinding
    private lateinit var fileAccess: FileAccess

    private var sourceFile: File? = null
    private var sourceName = ""
    private var pageCount = 0
    private var scan: WatermarkScanner.Result? = null

    /** 勾选状态：候选 key → CheckBox */
    private val annotChecks = LinkedHashMap<String, CheckBox>()
    private val xobjChecks = LinkedHashMap<String, CheckBox>()
    private val textChecks = LinkedHashMap<String, CheckBox>()

    private var wholeTextBlock = true

    private val pickPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadPdf(uri)
    }

    private val createDoc = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri -> if (uri != null) doExport(uri) }

    private var pendingOverwrite = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityWatermarkRemoveBinding.inflate(layoutInflater)
        setContentView(b.root)
        supportActionBar?.title = "去水印"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        fileAccess = FileAccess(this)

        b.btnWholeBlock.isChecked = true
        b.btnPickPdf.setOnClickListener {
            pickPdf.launch(arrayOf("application/pdf", "application/octet-stream", "*/*"))
        }
        b.btnScan.setOnClickListener { rescan() }
        b.btnAddText.setOnClickListener { addCustomText() }
        b.btnExport.setOnClickListener { export() }

        b.tgTextMode.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            wholeTextBlock = id == R.id.btnWholeBlock
        }

        b.cgRange.setOnCheckedStateChangeListener { _, ids ->
            val range = ids.firstOrNull() == R.id.chipRange
            val vis = if (range) View.VISIBLE else View.GONE
            b.etFrom.visibility = vis
            b.etTo.visibility = vis
            b.tvDash.visibility = vis
            if (range) {
                if (b.etFrom.text.isNullOrBlank()) b.etFrom.setText("1")
                if (b.etTo.text.isNullOrBlank()) b.etTo.setText(pageCount.toString())
            }
        }
        listOf(b.etFrom, b.etTo).forEach { et ->
            et.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) (v as android.widget.EditText).selectAll()
            }
        }

        pickPdf.launch(arrayOf("application/pdf", "application/octet-stream", "*/*"))
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    // ---------------------------------------------------------------- 加载

    private fun loadPdf(uri: Uri) {
        b.tvStatus.text = "正在读取…"
        lifecycleScope.launch {
            when (val opened = withContext(Dispatchers.IO) { PdfOpen.open(fileAccess, uri, null) }) {
                is PdfOpen.Result.Success -> {
                    opened.document.close()
                    val f = opened.cachedFile
                    val name = opened.displayName
                    val pages = opened.pageCount
                    sourceFile = f
                    sourceUri = uri
                    sourceName = name
                    pageCount = pages
                    b.tvFile.text = "$name（$pages 页）"
                    b.btnScan.visibility = View.VISIBLE
                    b.etFrom.setText("1")
                    b.etTo.setText(pages.toString())
                    rescan()
                }
                is PdfOpen.Result.NeedPassword -> {
                    b.tvStatus.text = "该文件需要密码"
                    PdfPasswordDialogs.showNeedPassword(this@WatermarkRemoveActivity, opened.displayName, uri)
                }
                is PdfOpen.Result.Failure -> {
                    val msg = PdfError.userMessage(opened.cause ?: Exception(opened.message))
                    b.tvStatus.text = msg
                    toast(msg)
                }
            }
        }
    }

    private var sourceUri: Uri? = null

    // ---------------------------------------------------------------- 扫描

    private fun rescan() {
        val file = sourceFile ?: return
        b.tvStatus.text = "正在扫描…"
        b.btnScan.isEnabled = false
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val mem = MemoryProfile.pick(
                        totalBytes = file.length(),
                        scratchDir = fileAccess.scratchDir,
                        mode = SettingsStore.memoryMode,
                        scratchLimit = SettingsStore.scratchLimit,
                    )
                    WatermarkScanner.scan(file, mem)
                }
            }
            b.btnScan.isEnabled = true
            r.fold(
                onSuccess = { result ->
                    scan = result
                    renderCandidates(result)
                },
                onFailure = { e ->
                    b.tvStatus.text = "扫描失败：${e.message}"
                },
            )
        }
    }

    private fun renderCandidates(result: WatermarkScanner.Result) {
        annotChecks.clear()
        xobjChecks.clear()
        textChecks.clear()
        b.boxAnnots.removeAllViews()
        b.boxXobjs.removeAllViews()
        b.boxTexts.removeAllViews()

        // ① 注释
        b.boxAnnots.visibility = if (result.annotations.isEmpty()) View.GONE else View.VISIBLE
        b.tvAnnotTitle.visibility = b.boxAnnots.visibility
        result.annotations.forEach { c ->
            val cb = CheckBox(this).apply {
                text = "${c.subtype}　${c.occurrences} 处 / ${c.pageCount} 页"
                textSize = 12.5f
                isChecked = true
                setPadding(0, 4, 0, 4)
            }
            annotChecks[c.subtype] = cb
            b.boxAnnots.addView(cb)
        }

        // ② 对象
        b.boxXobjs.visibility = if (result.xobjects.isEmpty()) View.GONE else View.VISIBLE
        b.tvXobjTitle.visibility = b.boxXobjs.visibility
        result.xobjects.forEach { c ->
            val cb = CheckBox(this).apply {
                text = "${c.name}（${c.kind}）　${c.pageCount} 页 / 绘制 ${c.occurrences} 次"
                textSize = 12.5f
                isChecked = false
                setPadding(0, 4, 0, 4)
            }
            xobjChecks[c.name] = cb
            b.boxXobjs.addView(cb)
        }

        // ③ 文字
        b.boxTexts.visibility = if (result.texts.isEmpty()) View.GONE else View.VISIBLE
        b.tvTextTitle.visibility = b.boxTexts.visibility
        result.texts.forEach { c ->
            val desc = buildString {
                append('"').append(c.text.take(28)).append('"')
                append("　${c.occurrences} 次 / ${c.pageCount} 页")
                if (c.minSize > 0f) {
                    append("　字号 ")
                    append(if (c.maxSize - c.minSize < 0.5f) c.minSize.toInt().toString()
                    else "${c.minSize.toInt()}–${c.maxSize.toInt()}")
                }
            }
            val cb = CheckBox(this).apply {
                text = desc
                textSize = 12.5f
                isChecked = false
                setPadding(0, 4, 0, 4)
            }
            textChecks[c.text] = cb
            b.boxTexts.addView(cb)
        }

        b.tvStatus.text = when {
            result.isEmpty -> "没有检测到可删除的水印（可能是烧录型，无法去除）"
            else -> "扫描完成：注释 ${result.annotations.size} 类 / 对象 ${result.xobjects.size} 个 / " +
                "文字 ${result.texts.size} 条。勾选要删除的项目后导出。"
        }
    }

    private fun addCustomText() {
        val t = b.etCustomText.text?.toString()?.trim().orEmpty()
        if (t.isEmpty()) return toast("请输入水印文字")
        // 如果已有同名项，直接勾选
        textChecks[t]?.let { it.isChecked = true; return }
        val cb = CheckBox(this).apply {
            text = "\"$t\"　（手动指定）"
            textSize = 12.5f
            isChecked = true
            setPadding(0, 4, 0, 4)
        }
        textChecks[t] = cb
        b.boxTexts.addView(cb)
        b.boxTexts.visibility = View.VISIBLE
        b.tvTextTitle.visibility = View.VISIBLE
        b.etCustomText.setText("")
    }

    // ---------------------------------------------------------------- 导出

    private fun export() {
        val file = sourceFile ?: return toast("请先选择 PDF")
        val plan = buildPlan()
        if (plan.isEmpty) return toast("请先勾选要删除的水印")

        val base = sourceName.removeSuffix(".pdf").removeSuffix(".PDF").ifBlank { "文件" }
        WmSaveHelper.askSaveMode(
            activity = this,
            fileAccess = fileAccess,
            sourceUri = sourceUri,
            onSaveAs = {
                pendingOverwrite = false
                createDoc.launch("${base}_去水印.pdf")
            },
            onOverwrite = { srcUri ->
                pendingOverwrite = true
                doRemove(target = srcUri, overwrite = true)
            },
        )
    }

    private fun buildPlan(): WatermarkRemover.Plan {
        val selection = if (b.cgRange.checkedChipId == R.id.chipRange) {
            PageSelection.Range(
                b.etFrom.text?.toString()?.toIntOrNull() ?: 1,
                b.etTo.text?.toString()?.toIntOrNull() ?: pageCount,
            )
        } else PageSelection.All

        return WatermarkRemover.Plan(
            annotationSubtypes = annotChecks.filterValues { it.isChecked }.keys.toSet(),
            xobjectNames = xobjChecks.filterValues { it.isChecked }.keys.toSet(),
            texts = textChecks.filterValues { it.isChecked }.keys.toSet(),
            wholeTextBlock = wholeTextBlock,
            pageSelection = selection,
        )
    }

    private fun doExport(target: Uri) {
        doRemove(target = target, overwrite = false)
    }

    private fun doRemove(target: Uri, overwrite: Boolean) {
        val src = sourceFile ?: return toast("源文件丢失")
        val plan = buildPlan()
        b.btnExport.isEnabled = false
        b.btnExport.text = if (overwrite) "正在覆盖…" else "正在处理…"

        lifecycleScope.launch {
            val tmp = File(fileAccess.cacheDir, "wmr_${System.currentTimeMillis()}.pdf")
            val result = withContext(Dispatchers.IO) {
                try {
                    val mem = MemoryProfile.pick(
                        totalBytes = src.length(),
                        scratchDir = fileAccess.scratchDir,
                        mode = SettingsStore.memoryMode,
                        scratchLimit = SettingsStore.scratchLimit,
                    )
                    val r = WatermarkRemover.apply(src, tmp, plan, mem)
                    if (!r.ok) return@withContext r

                    val saved = WmSaveHelper.write(
                        activity = this@WatermarkRemoveActivity,
                        fileAccess = fileAccess,
                        work = tmp,
                        targetUri = target,
                        overwrite = overwrite,
                        expectedPages = pageCount,
                    )
                    if (!saved.ok) {
                        WatermarkRemover.Result(false, message = saved.message)
                    } else {
                        r
                    }
                } catch (e: Throwable) {
                    WatermarkRemover.Result(false, message = e.message ?: "写入失败")
                } finally {
                    runCatching { tmp.delete() }
                }
            }
            b.btnExport.isEnabled = true
            b.btnExport.text = "去除选中并另存"

            if (result.ok) {
                WmSaveHelper.showDone(
                    activity = this@WatermarkRemoveActivity,
                    title = if (overwrite) "处理完成（已覆盖原文件）" else "处理完成",
                    message = "已处理 ${result.pagesModified} 页：\n" +
                        "注释 ${result.annotationsRemoved} 个\n" +
                        "图形对象 ${result.xobjectsRemoved} 处\n" +
                        "文字 ${result.textOpsRemoved} 处\n\n" +
                        "建议打开结果逐页核对；烧录型水印无法通过本功能去除。",
                    previewUri = target,
                    previewTitle = "去水印结果",
                )
                // 覆盖后原文件已变，重新扫描一次
                if (overwrite) rescan()
            } else {
                AlertDialog.Builder(this@WatermarkRemoveActivity)
                    .setTitle("处理失败")
                    .setMessage(result.message ?: "未知错误")
                    .setPositiveButton("确定", null)
                    .show()
            }
        }
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}