package com.angler.pdftool.ui.ink

import androidx.core.widget.doAfterTextChanged
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.angler.pdftool.R
import com.angler.pdftool.core.image.ImageDecoder
import com.angler.pdftool.core.ink.InkEditorState
import com.angler.pdftool.core.ink.InkExporter
import com.angler.pdftool.core.ink.InkStroke
import com.angler.pdftool.core.ink.InkTool
import com.angler.pdftool.core.ink.NormPoint
import com.angler.pdftool.core.ink.Sticker
import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.core.pdf.MemoryProfile
import com.angler.pdftool.core.pdf.PdfPageRenderer
import com.angler.pdftool.core.pdf.PdfOpen
import com.angler.pdftool.ui.common.PdfPasswordDialogs
import com.angler.pdftool.core.pdf.PdfError
import com.angler.pdftool.core.settings.SettingsStore
import com.angler.pdftool.databinding.ActivityInkBinding
import com.angler.pdftool.ui.reader.PdfReaderActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 功能区 2：涂鸦贴图（独立入口，逐页编辑）。
 *
 * 流程：选 PDF → 画布 → 逐页涂鸦/贴图 → 导出。
 */
class InkActivity : AppCompatActivity() {

    private lateinit var b: ActivityInkBinding
    private lateinit var fileAccess: FileAccess

    private var sourceFile: File? = null
    private var sourceUri: Uri? = null
    /** 原始文件名（用于默认导出名，不能用缓存文件名，会带哈希前缀） */
    private var sourceName: String = "标注"
    private var renderer: PdfPageRenderer? = null
    private var pageCount = 0
    private var currentPage = 0
    private var pageBitmap: Bitmap? = null

    private val state = InkEditorState()

    private val presetColors = intArrayOf(
        0xFF000000.toInt(), 0xFFE53935.toInt(), 0xFFFB8C00.toInt(),
        0xFFFDD835.toInt(), 0xFF43A047.toInt(), 0xFF1E88E5.toInt(),
        0xFF8E24AA.toInt(), 0xFFFFFFFF.toInt(),
    )

    private val openPdf = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) loadPdf(uri) }

    private val pickSticker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) addStickerFrom(uri) }

    private val createDoc = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri -> if (uri != null) doExport(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityInkBinding.inflate(layoutInflater)
        setContentView(b.root)
        supportActionBar?.title = "涂鸦贴图"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        fileAccess = FileAccess(this)
        setupTools()
        setupColors()
        setupWidth()
        setupActions()

        openPdf.launch(arrayOf("application/pdf", "*/*"))
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    override fun onDestroy() {
        super.onDestroy()
        renderer?.close()
        renderer = null
        pageBitmap?.let { runCatching { it.recycle() } }
        pageBitmap = null
    }

    // ---------------------------------------------------------------- 加载

    private fun loadPdf(uri: Uri) {
        setBusy(true)
        lifecycleScope.launch {
            // 统一密码处理：需要密码时弹「此 PDF 需要密码」对话框，不再用 toast
            when (val opened = withContext(Dispatchers.IO) { PdfOpen.open(fileAccess, uri, null) }) {
                is PdfOpen.Result.Success -> {
                    val count = opened.pageCount
                    val name = opened.displayName
                    opened.document.close()
                    val rend = withContext(Dispatchers.IO) {
                        runCatching { PdfPageRenderer(opened.cachedFile) }.getOrNull()
                    }
                    setBusy(false)
                    if (rend == null || count <= 0) {
                        toast("这份 PDF 没有页面")
                        finish()
                        return@launch
                    }
                    sourceFile = opened.cachedFile
                    sourceUri = uri
                    sourceName = name
                    renderer = rend
                    pageCount = count
                    showPage(0)
                }
                is PdfOpen.Result.NeedPassword -> {
                    setBusy(false)
                    PdfPasswordDialogs.showNeedPassword(this@InkActivity, opened.displayName, uri)
                    finish()
                }
                is PdfOpen.Result.Failure -> {
                    setBusy(false)
                    toast(PdfError.userMessage(opened.cause ?: Exception(opened.message)))
                    finish()
                }
            }
        }
    }
    // ---------------------------------------------------------------- 翻页

    private fun showPage(index: Int) {
        val rend = renderer ?: return
        val target = index.coerceIn(0, pageCount - 1)
        currentPage = target
        b.tvPageInfo.text = "${target + 1} / $pageCount"

        setBusy(true)
        lifecycleScope.launch {
            val w = b.canvas.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            val h = b.canvas.height.takeIf { it > 0 } ?: (resources.displayMetrics.heightPixels / 2)
            val bmp = withContext(Dispatchers.IO) { rend.render(target, w, h) }
            setBusy(false)
            if (bmp == null) { toast("第 ${target + 1} 页渲染失败"); return@launch }
            pageBitmap?.let { runCatching { it.recycle() } }
            pageBitmap = bmp
            b.canvas.clearStickerCache()
            b.canvas.setPage(bmp, state.page(target))
            b.btnDeleteSticker.isEnabled = false
        }
    }

    // ---------------------------------------------------------------- 工具

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private fun setupTools() {
        b.cgTool.setOnCheckedStateChangeListener { _, ids ->
            val id = ids.firstOrNull() ?: return@setOnCheckedStateChangeListener
            b.canvas.tool = when (id) {
                R.id.chipMarker -> InkTool.MARKER
                R.id.chipHighlighter -> InkTool.HIGHLIGHTER
                R.id.chipEraser -> InkTool.ERASER
                R.id.chipSelect -> InkTool.SELECT
                else -> InkTool.PEN
            }
            if (b.canvas.tool != InkTool.SELECT) {
                b.canvas.clearSelection()
                b.btnDeleteSticker.isEnabled = false
            }
        }

        b.canvas.onStrokeFinished = { stroke ->
            state.addStroke(currentPage, stroke)
            b.canvas.setInk(state.page(currentPage))
            refreshUndoRedo()
        }
        b.canvas.onEraseBegin = {
            state.beginErase(currentPage)
        }
        b.canvas.onEraseAt = { p: NormPoint, r: Float ->
            if (state.eraseAtPartial(currentPage, p.x, p.y, r)) {
                b.canvas.setInk(state.page(currentPage))
            }
        }
        b.canvas.onEraseEnd = {
            if (state.endErase(currentPage)) refreshUndoRedo()
        }
        b.canvas.onSelectionChanged = { s ->
            b.btnDeleteSticker.isEnabled = s != null
        }
        b.canvas.onStickerChanged = { old, new ->
            state.updateSticker(currentPage, old, new)
            refreshUndoRedo()
        }
    }


    private var currentColor = presetColors[0]
    /** 用户自定义颜色（色盘选出来的） */
    private var customColor: Int? = null
    private val swatchViews = mutableListOf<View>()
    private val swatchColors = mutableListOf<Int>()

    private fun setupColors() {
        // 给颜色行垫一层浅灰底：黑色选中时反色描边是白色，白底上会看不见
        val d = resources.displayMetrics.density
        b.colorRow.background = GradientDrawable().apply {
            cornerRadius = 26f * d
            setColor(0xFFE9E9EC.toInt())
        }
        val pad = (3 * d).toInt()
        b.colorRow.setPadding(pad, pad, pad, pad)
        rebuildColorRow()
    }

    /** 重建颜色行：8 预设 +（用过色盘后出现的）自定义色 + 「＋」 */
    private fun rebuildColorRow() {
        b.colorRow.removeAllViews()
        swatchViews.clear()
        swatchColors.clear()

        val colors = ArrayList<Int>(presetColors.toList())
        customColor?.let { if (it !in presetColors) colors.add(it) }
        colors.forEach { addSwatch(it) }
        addPlusSwatch()
        refreshSwatchStates()
    }

    private fun swatchSize() = (40 * resources.displayMetrics.density).toInt()
    private fun swatchMargin() = (6 * resources.displayMetrics.density).toInt()

    private fun addSwatch(color: Int) {
        val size = swatchSize()
        val v = View(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(size, size).also {
                it.setMargins(swatchMargin(), swatchMargin(), swatchMargin(), swatchMargin())
            }
            setOnClickListener { selectColor(color) }
        }
        b.colorRow.addView(v)
        swatchViews.add(v)
        swatchColors.add(color)
    }

    /** 末尾的「＋」：打开 HSV 色盘 */
    private fun addPlusSwatch() {
        val size = swatchSize()
        val tv = TextView(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(size, size).also {
                it.setMargins(swatchMargin(), swatchMargin(), swatchMargin(), swatchMargin())
            }
            text = "＋"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(0xFF444444.toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFF7F7F7.toInt())
                setStroke((1.5f * resources.displayMetrics.density).toInt().coerceAtLeast(1),
                    0xFF999999.toInt())
            }
            contentDescription = "自定义颜色"
            setOnClickListener { showColorPicker() }
        }
        b.colorRow.addView(tv)
    }

    /**
     * 刷新色块选中态：
     * 选中 → 反色描边 + 加粗 + 轻微放大（原来只有改颜色，色块本身毫无提示）
     */
    private fun refreshSwatchStates() {
        val d = resources.displayMetrics.density
        swatchViews.forEachIndexed { i, v ->
            val color = swatchColors[i]
            val sel = color == currentColor
            v.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                if (sel) {
                    setStroke((3.5f * d).toInt().coerceAtLeast(2), invertForBorder(color))
                } else {
                    setStroke((1.5f * d).toInt().coerceAtLeast(1), 0xFF888888.toInt())
                }
            }
            v.scaleX = if (sel) 1.18f else 1f
            v.scaleY = if (sel) 1.18f else 1f
        }
    }

    /**
     * 取「对应反色」做描边：RGB 逐通道取反。
     * 黑→白、白→黑、红→青、黄→蓝，对比都很强。
     * （不用亮度判黑白的做法，那样红色得到白边，在浅色背景上不够醒目）
     */
    private fun invertForBorder(c: Int): Int =
        (0xFFFFFF xor (c and 0xFFFFFF)) or 0xFF000000.toInt()

    private fun selectColor(color: Int) {
        currentColor = color
        b.canvas.strokeColor = color
        refreshSwatchStates()
    }

    private fun showColorPicker() {
        val v = layoutInflater.inflate(R.layout.dialog_hsv_picker, null)
        val picker = v.findViewById<HsvPickerView>(R.id.picker)
        val preview = v.findViewById<View>(R.id.vPreview)
        val etHex = v.findViewById<android.widget.EditText>(R.id.etHex)
        val d = resources.displayMetrics.density

        // 防循环：色盘 → 输入框 时不要再次触发输入框的监听
        var updatingFromPicker = false

        fun renderPreview(c: Int) {
            preview.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(c)
                setStroke((2f * d).toInt().coerceAtLeast(1), 0xFF888888.toInt())
            }
        }

        fun toHex(c: Int) = String.format("#%06X", 0xFFFFFF and c)

        /** 解析用户输入，失败返回 null */
        fun parseHex(raw: String): Int? {
            val s = raw.trim().removePrefix("#")
            if (s.length != 6) return null
            if (!s.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) return null
            return (0xFF000000.toInt()) or s.toLong(16).toInt()
        }

        /** 色盘变化 → 同步预览 + 输入框 */
        fun onPickerColor(c: Int) {
            renderPreview(c)
            updatingFromPicker = true
            etHex.setText(toHex(c))
            etHex.setSelection(etHex.text.length)
            updatingFromPicker = false
            etHex.error = null
        }

        customColor?.let { picker.setColor(it) }
        picker.onColorChanged = { onPickerColor(it) }
        onPickerColor(picker.currentColor())

        // 输入框 → 同步预览 + 色盘
        etHex.doAfterTextChanged { s ->
            if (updatingFromPicker) return@doAfterTextChanged
            val c = parseHex(s?.toString() ?: "")
            if (c == null) {
                etHex.error = "格式：RRGGBB（6 位十六进制）"
            } else {
                etHex.error = null
                renderPreview(c)
                picker.setColor(c, notify = false)
            }
        }

        AlertDialog.Builder(this)
            .setTitle("自定义颜色")
            .setView(v)
            .setPositiveButton("使用") { _, _ ->
                val typed = parseHex(etHex.text?.toString() ?: "")
                val c = typed ?: picker.currentColor() or 0xFF000000.toInt()
                customColor = c
                rebuildColorRow()
                selectColor(c)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
    private fun setupWidth() {
        b.sbWidth.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                val px = progress + 1
                b.tvWidthValue.text = px.toString()
                // 线宽归一化：屏幕 px / 页面显示宽度
                val pageW = b.canvas.width.toFloat().takeIf { it > 0 } ?: 1000f
                b.canvas.strokeWidthNorm = (px / pageW).coerceIn(0.001f, 0.06f)
                // 橡皮直径比笔粗一些，1..30 → 20..136 px
                b.canvas.eraserDiameterPx = 16f + px * 4f
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
        })
        b.sbWidth.progress = 4
        b.tvWidthValue.text = "5"
        val pageW = resources.displayMetrics.widthPixels.toFloat()
        b.canvas.strokeWidthNorm = (5 / pageW).coerceIn(0.001f, 0.06f)
        b.canvas.eraserDiameterPx = 16f + 5 * 4f
    }

    private fun setupActions() {
        b.btnPrevPage.setOnClickListener { showPage(currentPage - 1) }
        b.btnNextPage.setOnClickListener { showPage(currentPage + 1) }

        b.btnUndo.setOnClickListener {
            val p = state.undo()
            if (p != null) {
                if (p == currentPage) b.canvas.setInk(state.page(currentPage))
                refreshUndoRedo()
            }
        }
        b.btnRedo.setOnClickListener {
            val p = state.redo()
            if (p != null) {
                if (p == currentPage) b.canvas.setInk(state.page(currentPage))
                refreshUndoRedo()
            }
        }

        b.btnSticker.setOnClickListener {
            pickSticker.launch(arrayOf("image/*"))
        }
        b.btnDeleteSticker.setOnClickListener {
            val sel = b.canvas.currentSelection() ?: return@setOnClickListener
            if (state.removeSticker(currentPage, sel)) {
                b.canvas.clearSelection()
                b.canvas.setInk(state.page(currentPage))
                b.btnDeleteSticker.isEnabled = false
                refreshUndoRedo()
            }
        }
        b.btnExport.setOnClickListener { startExport() }

        refreshUndoRedo()
    }

    private fun refreshUndoRedo() {
        b.btnUndo.isEnabled = state.canUndo()
        b.btnRedo.isEnabled = state.canRedo()
        b.btnUndo.alpha = if (state.canUndo()) 1f else 0.4f
        b.btnRedo.alpha = if (state.canRedo()) 1f else 0.4f
    }

    // ---------------------------------------------------------------- 贴图

    private fun addStickerFrom(uri: Uri) {
        lifecycleScope.launch {
            setBusy(true, "正在导入图片…")
            val file = withContext(Dispatchers.IO) {
                runCatching {
                    val f = fileAccess.copyToCache(uri)
                    val probe = ImageDecoder.decode(f, maxEdgePx = 64, applyExif = false)
                    val bmp = probe.bitmap
                    bmp?.recycle()
                    if (bmp == null) error("无法识别的图片格式（不支持 TIFF）")
                    f
                }
            }
            setBusy(false)
            file.fold(
                onSuccess = { f ->
                    val probe = withContext(Dispatchers.IO) {
                        ImageDecoder.decode(f, maxEdgePx = 1024, applyExif = true).bitmap
                    }
                    val aspect = if (probe != null && probe.width > 0) {
                        probe.height.toFloat() / probe.width
                    } else 1f
                    probe?.recycle()

                    // 默认占页面宽度 35%，居中
                    // 注意：wNorm 相对页宽、hNorm 相对页高，必须乘页面宽高比才能保持图片原始比例
                    val wNorm = 0.35f
                    val pageAspect = b.canvas.pageDisplayAspect()
                    val hNorm = (wNorm * pageAspect * aspect).coerceIn(0.05f, 0.9f)
                    val sticker = Sticker(f, cx = 0.5f, cy = 0.5f, wNorm = wNorm, hNorm = hNorm)
                    state.addSticker(currentPage, sticker)
                    b.canvas.setInk(state.page(currentPage))
                    b.canvas.selectStickerByRef(sticker)
                    // 自动切到「移动贴图」便于调整
                    b.cgTool.check(R.id.chipSelect)
                    refreshUndoRedo()
                    toast("已插入，切到「移动贴图」可拖动/双指缩放")
                },
                onFailure = { e -> toast(e.message ?: "导入失败") }
            )
        }
    }

    // ---------------------------------------------------------------- 导出

    private fun startExport() {
        val pages = state.editedPages()
        if (pages.isEmpty()) {
            toast("还没有任何涂鸦或贴图")
            return
        }
        val base = sourceName.removeSuffix(".pdf").removeSuffix(".PDF").ifBlank { "标注" }
        AlertDialog.Builder(this)
            .setTitle("导出")
            .setMessage("已编辑 ${pages.size} 页，共 ${state.totalStrokes()} 笔。\n导出为新的 PDF？")
            .setPositiveButton("另存为") { _, _ -> createDoc.launch("${base}_标注.pdf") }
            .setNeutralButton("覆盖原文件") { _, _ ->
                val uri = sourceUri
                if (uri == null) { toast("没有源文件"); return@setNeutralButton }
                if (!fileAccess.canWrite(uri)) { toast("原文件只读，请另存"); return@setNeutralButton }
                doExport(uri, overwrite = true)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun doExport(targetUri: Uri, overwrite: Boolean = false) {
        val src = sourceFile ?: run { toast("源文件丢失"); return }
        val map = state.editedPages().associateWith { state.page(it) }
        setBusy(true, "正在导出…")

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val work = File(fileAccess.cacheDir, "ink_${System.currentTimeMillis()}.pdf")
                try {
                    val mem = MemoryProfile.pick(
                        totalBytes = src.length(),
                        scratchDir = fileAccess.scratchDir,
                        mode = SettingsStore.memoryMode,
                        scratchLimit = SettingsStore.scratchLimit,
                    )
                    val r = InkExporter.export(src, map, work, mem)
                    if (!r.ok) return@withContext r to null

                    if (overwrite) {
                        // 覆盖：先写 journal 再动原文件（与页面组装同一套安全流程）
                        val backup = File(fileAccess.backupDir, "ink_backup_${System.currentTimeMillis()}.pdf")
                        com.angler.pdftool.core.checkpoint.OverwriteJournal.begin(
                            applicationContext, targetUri, backup
                        )
                        runCatching {
                            contentResolver.openInputStream(targetUri)?.use { i ->
                                backup.outputStream().use { o -> i.copyTo(o) }
                            }
                        }
                        try {
                            fileAccess.openOutput(targetUri).use { o ->
                                work.inputStream().use { i -> i.copyTo(o) }
                            }
                            com.angler.pdftool.core.checkpoint.OverwriteJournal.commit(applicationContext)
                            runCatching { backup.delete() }
                            r to targetUri
                        } catch (e: Throwable) {
                            runCatching {
                                fileAccess.openOutput(targetUri).use { o ->
                                    backup.inputStream().use { i -> i.copyTo(o) }
                                }
                            }
                            com.angler.pdftool.core.checkpoint.OverwriteJournal.commit(applicationContext)
                            InkExporter.Result(false, 0, "覆盖失败：${e.message}（已恢复）") to null
                        }
                    } else {
                        fileAccess.openOutput(targetUri).use { o ->
                            work.inputStream().use { i -> i.copyTo(o) }
                        }
                        r to targetUri
                    }
                } finally {
                    runCatching { work.delete() }
                }
            }
            setBusy(false)
            val (r, tgt) = result
            if (r.ok) {
                AlertDialog.Builder(this@InkActivity)
                    .setTitle("导出成功")
                    .setMessage("已写入 ${r.editedPages} 页标注")
                    .setPositiveButton("预览") { _, _ ->
                        tgt?.let {
                            startActivity(
                                Intent(this@InkActivity, PdfReaderActivity::class.java)
                                    .putExtra(PdfReaderActivity.EXTRA_URI, it.toString())
                            )
                        }
                    }
                    .setNegativeButton(R.string.close, null)
                    .show()
            } else {
                AlertDialog.Builder(this@InkActivity)
                    .setTitle("导出失败")
                    .setMessage(r.message ?: "未知错误")
                    .setPositiveButton(R.string.ok, null)
                    .show()
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun setBusy(busy: Boolean, text: String? = null) {
        b.pbBusy.visibility = if (busy) View.VISIBLE else View.GONE
        b.btnExport.isEnabled = !busy
        b.btnSticker.isEnabled = !busy
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}