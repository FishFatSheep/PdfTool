package com.angler.pdftool.ui.whiteboard

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.angler.pdftool.R
import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.ui.common.PdfPasswordDialogs
import com.angler.pdftool.core.pdf.PdfOpen
import com.angler.pdftool.core.pdf.PdfError
import com.angler.pdftool.core.whiteboard.PageSizes
import com.angler.pdftool.core.whiteboard.WbInsertPlan
import com.angler.pdftool.core.whiteboard.WhiteboardDocument
import com.angler.pdftool.databinding.ActivityWhiteboardStartBinding
import com.angler.pdftool.databinding.DialogWbInsertBinding
import com.tom_roush.pdfbox.pdmodel.PDDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 白板起始页：两个子功能区
 *  - 完全新建白板
 *  - 插入到已有 PDF（模式 B）
 */
class WhiteboardStartActivity : AppCompatActivity() {

    private lateinit var b: ActivityWhiteboardStartBinding
    private lateinit var fileAccess: FileAccess

    private val pickPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) prepareInsert(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityWhiteboardStartBinding.inflate(layoutInflater)
        setContentView(b.root)
        supportActionBar?.title = "白板"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        fileAccess = FileAccess(this)

        b.cardNew.setOnClickListener {
            startActivity(Intent(this, WhiteboardActivity::class.java))
        }
        b.cardInsert.setOnClickListener {
            pickPdf.launch(arrayOf("application/pdf"))
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    // ---------------------------------------------------------------- 模式 B 准备

    /** 复制到缓存并读取页数 / 各页尺寸 */
    private fun prepareInsert(uri: Uri) {
        lifecycleScope.launch {
            // 统一密码处理：加密文件弹「此 PDF 需要密码」，不再抛英文异常
            when (val opened = withContext(Dispatchers.IO) { PdfOpen.open(fileAccess, uri, null) }) {
                is PdfOpen.Result.Success -> {
                    val sizes = withContext(Dispatchers.IO) {
                        runCatching {
                            opened.document.use { doc ->
                                (0 until doc.numberOfPages).map { i ->
                                    val page = doc.getPage(i)
                                    val box = page.mediaBox
                                    val rot = ((page.rotation % 360) + 360) % 360
                                    val w = if (rot == 90 || rot == 270) box.height else box.width
                                    val h = if (rot == 90 || rot == 270) box.width else box.height
                                    WbInsertPlan.PageSizePtChoice(w, h)
                                }
                            }
                        }.getOrElse { emptyList() }
                    }
                    if (sizes.isEmpty()) {
                        toast("这份 PDF 没有页面")
                        return@launch
                    }
                    showInsertDialog(opened.cachedFile, uri.toString(), sizes)
                }
                is PdfOpen.Result.NeedPassword -> {
                    PdfPasswordDialogs.showNeedPassword(this@WhiteboardStartActivity, opened.displayName, uri)
                }
                is PdfOpen.Result.Failure -> {
                    toast(PdfError.userMessage(opened.cause ?: Exception(opened.message)))
                }
            }
        }
    }

    private fun showInsertDialog(
        file: File,
        sourceUri: String,
        sizes: List<WbInsertPlan.PageSizePtChoice>,
    ) {
        val dlg = DialogWbInsertBinding.inflate(layoutInflater)
        val pageCount = sizes.size
        val mixed = WbInsertPlan.hasMixedSizes(sizes)

        dlg.tvInsertFile.text = "文件：${file.name.take(40)}（$pageCount 页）"
        dlg.etInsertAfter.setText(pageCount.toString())
        dlg.btnPosStart.setOnClickListener { dlg.etInsertAfter.setText("0") }
        dlg.btnPosEnd.setOnClickListener { dlg.etInsertAfter.setText(pageCount.toString()) }

        // 自定义尺寸存储
        var customW = 0f
        var customH = 0f

        fun updateHint() {
            val after = dlg.etInsertAfter.text?.toString()?.toIntOrNull()?.coerceIn(0, pageCount) ?: pageCount
            val def = WbInsertPlan.defaultInsertSize(sizes, after)
            val label = PageSizes.labelOf(def.widthPt, def.heightPt)
            dlg.chipMatchPdf.text = "与 PDF 一致（$label）"
            dlg.tvInsertHint.text = buildString {
                if (mixed) append("该 PDF 各页尺寸不统一，默认沿用插入位置附近页面的尺寸。\n")
                append("原 PDF 页面为只读，仅插入的白板页可编辑。")
            }
        }
        updateHint()
        dlg.etInsertAfter.setOnFocusChangeListener { _, _ -> updateHint() }

        dlg.cgInsertSize.setOnCheckedStateChangeListener { _, ids ->
            if (ids.firstOrNull() == R.id.chipCustomSize) {
                showCustomSizeInput(customW, customH) { w, h ->
                    customW = w
                    customH = h
                }
            }
        }

        AlertDialog.Builder(this)
            .setTitle("插入白板页")
            .setView(dlg.root)
            .setPositiveButton("开始编辑") { _, _ ->
                val after = dlg.etInsertAfter.text?.toString()?.toIntOrNull()
                    ?.coerceIn(0, pageCount) ?: pageCount
                val count = dlg.etBlankCount.text?.toString()?.toIntOrNull()
                    ?.coerceIn(1, WhiteboardDocument.MAX_INSERT_PAGES) ?: 1

                val def = WbInsertPlan.defaultInsertSize(sizes, after)
                val (w, h) = when (dlg.cgInsertSize.checkedChipId) {
                    R.id.chipA4 -> 595.28f to 841.89f
                    R.id.chipA5 -> 419.53f to 595.28f
                    R.id.chipCustomSize -> if (customW > 0f) customW to customH else def.widthPt to def.heightPt
                    else -> def.widthPt to def.heightPt
                }

                startActivity(
                    Intent(this, WhiteboardActivity::class.java).apply {
                        putExtra(WhiteboardActivity.EXTRA_SOURCE_PATH, file.absolutePath)
                        putExtra(WhiteboardActivity.EXTRA_SOURCE_URI, sourceUri)
                        putExtra(WhiteboardActivity.EXTRA_INSERT_AFTER, after)
                        putExtra(WhiteboardActivity.EXTRA_BLANK_COUNT, count)
                        putExtra(WhiteboardActivity.EXTRA_BLANK_W, w)
                        putExtra(WhiteboardActivity.EXTRA_BLANK_H, h)
                        putExtra(
                            WhiteboardActivity.EXTRA_PAGE_SIZES,
                            FloatArray(sizes.size * 2) { i ->
                                if (i % 2 == 0) sizes[i / 2].widthPt else sizes[i / 2].heightPt
                            },
                        )
                    }
                )
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showCustomSizeInput(curW: Float, curH: Float, onDone: (Float, Float) -> Unit) {
        val d = resources.displayMetrics.density
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), 0)
        }
        val etW = EditText(this).apply {
            hint = "宽 mm"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(PageSizes.ptToMm(if (curW > 0f) curW else 595.28f).toInt().toString())
        }
        val etH = EditText(this).apply {
            hint = "高 mm"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(PageSizes.ptToMm(if (curH > 0f) curH else 841.89f).toInt().toString())
        }
        container.addView(etW, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
        container.addView(etH, android.widget.LinearLayout.LayoutParams(0, -2, 1f))

        AlertDialog.Builder(this)
            .setTitle("自定义插入页尺寸（毫米）")
            .setView(container)
            .setPositiveButton("确定") { _, _ ->
                val mmW = etW.text?.toString()?.toFloatOrNull()
                val mmH = etH.text?.toString()?.toFloatOrNull()
                if (mmW == null || mmH == null || mmW <= 0f || mmH <= 0f) {
                    toast("请输入有效尺寸")
                    return@setPositiveButton
                }
                onDone(PageSizes.mmToPt(mmW), PageSizes.mmToPt(mmH))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}