package com.angler.pdftool.ui.watermark

import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.angler.pdftool.R
import com.angler.pdftool.core.font.FontProvider
import com.angler.pdftool.core.image.ImageDecoder
import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.core.pdf.MemoryProfile
import com.angler.pdftool.core.pdf.PdfPageRenderer
import com.angler.pdftool.ui.common.PdfPasswordDialogs
import com.angler.pdftool.core.pdf.PdfOpen
import com.angler.pdftool.core.pdf.PdfError
import com.angler.pdftool.core.settings.SettingsStore
import com.angler.pdftool.core.watermark.PageSelection
import com.angler.pdftool.core.watermark.WatermarkConfig
import com.angler.pdftool.core.watermark.WatermarkEngine
import com.angler.pdftool.core.watermark.WatermarkKind
import com.angler.pdftool.core.watermark.WatermarkLayout
import com.angler.pdftool.databinding.ActivityWatermarkBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class WatermarkActivity : AppCompatActivity() {

    private lateinit var b: ActivityWatermarkBinding
    private lateinit var fileAccess: FileAccess

    private var sourceFile: File? = null
    private var sourceName = ""
    private var sourceUri: Uri? = null
    private var pageCount = 0
    private var pageW = 595.28f
    private var pageH = 841.89f
    private var renderer: PdfPageRenderer? = null

    private var imageFile: File? = null
    private var imageBitmap: Bitmap? = null

    private var currentColor = 0xFF909090.toInt()
    private var kind = WatermarkKind.TEXT
    private var layout = WatermarkLayout.TILE

    private var previewJob: Job? = null

    private val palette = intArrayOf(
        0xFF000000.toInt(), 0xFF909090.toInt(), 0xFFE53935.toInt(), 0xFFFB8C00.toInt(),
        0xFF1E88E5.toInt(), 0xFF43A047.toInt(), 0xFF8E24AA.toInt(), 0xFFFFFFFF.toInt(),
    )

    private val pickPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadPdf(uri)
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadImage(uri)
    }

    private val createDoc = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri -> if (uri != null) doExport(uri) }

    /** true = 覆盖原文件（此时不经过 SAF 另存对话框） */
    private var pendingOverwrite = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityWatermarkBinding.inflate(layoutInflater)
        setContentView(b.root)
        supportActionBar?.title = "水印"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        fileAccess = FileAccess(this)

        b.btnKindText.isChecked = true
        b.btnTile.isChecked = true
        b.chipMedium.isChecked = true

        buildPalette()
        setupListeners()
        updateSizeLabel()
        updateOffsetLabel()
        pickPdf.launch(arrayOf("application/pdf", "application/octet-stream", "*/*"))
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { renderer?.close() }
        runCatching { imageBitmap?.recycle() }
    }

    // ---------------------------------------------------------------- 选文件

    private fun loadPdf(uri: Uri) {
        lifecycleScope.launch {
            // 先统一预检：加密文件不再把英文异常甩给用户
            when (val opened = withContext(Dispatchers.IO) { PdfOpen.open(fileAccess, uri, null) }) {
                is PdfOpen.Result.Success -> {
                    opened.document.close()
                    val f = opened.cachedFile
                    val name = opened.displayName
                    val rend = withContext(Dispatchers.IO) {
                        runCatching { PdfPageRenderer(f) }.getOrNull()
                    }
                    if (rend == null || rend.pageCount <= 0) {
                        toast("这份 PDF 没有可显示的页面")
                        return@launch
                    }
                    runCatching { renderer?.close() }
                    sourceFile = f
                    sourceUri = uri
                    sourceName = name
                    renderer = rend
                    pageCount = rend.pageCount
                    b.tvFile.text = "$name（$pageCount 页）"
                    b.etFrom.setText("1")
                    b.etTo.setText(pageCount.toString())
                    b.tvPreviewHint.visibility = View.GONE
                    schedulePreview(0)
                }
                is PdfOpen.Result.NeedPassword -> {
                    PdfPasswordDialogs.showNeedPassword(this@WatermarkActivity, opened.displayName, uri)
                }
                is PdfOpen.Result.Failure -> {
                    toast(PdfError.userMessage(opened.cause ?: Exception(opened.message)))
                }
            }
        }
    }

    private fun loadImage(uri: Uri) {
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val f = fileAccess.copyToCache(uri)
                    val d = ImageDecoder.decode(f, maxEdgePx = 1200)
                    val bmp = d.bitmap ?: error(d.error ?: "图片解码失败")
                    f to bmp
                }
            }
            r.fold(
                onSuccess = { (f, bmp) ->
                    runCatching { imageBitmap?.recycle() }
                    imageFile = f
                    imageBitmap = bmp
                    b.tvImageName.text = f.name
                    schedulePreview()
                },
                onFailure = { e -> toast("图片读取失败：${e.message}") },
            )
        }
    }

    // ---------------------------------------------------------------- 监听

    private fun setupListeners() {
        b.btnPickPdf.setOnClickListener {
            pickPdf.launch(arrayOf("application/pdf", "application/octet-stream", "*/*"))
        }
        b.btnPickImage.setOnClickListener {
            pickImage.launch(arrayOf("image/*"))
        }

        b.tgKind.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            kind = if (checkedId == R.id.btnKindImage) WatermarkKind.IMAGE else WatermarkKind.TEXT
            b.groupText.visibility = if (kind == WatermarkKind.TEXT) View.VISIBLE else View.GONE
            b.groupImage.visibility = if (kind == WatermarkKind.IMAGE) View.VISIBLE else View.GONE
            applySizeRangeForKind()
            schedulePreview()
        }

        b.etText.addTextChangedListener(simpleWatcher { schedulePreview() })

        b.cgFont.setOnCheckedStateChangeListener { _, ids ->
            schedulePreview()
        }

        b.sliderSize.addOnChangeListener { _, _, _ ->
            updateSizeLabel()
            schedulePreview()
        }

        b.sliderAlpha.addOnChangeListener { _, v, _ ->
            b.tvAlphaLabel.text = "透明度 ${v.toInt()}%"
            schedulePreview()
        }

        b.sliderRotation.addOnChangeListener { _, v, _ ->
            b.tvRotationLabel.text = "角度 ${v.toInt()}°"
            schedulePreview()
        }

        b.tgLayout.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            layout = if (checkedId == R.id.btnSingle) WatermarkLayout.SINGLE else WatermarkLayout.TILE
            b.groupTile.visibility = if (layout == WatermarkLayout.TILE) View.VISIBLE else View.GONE
            b.groupSingle.visibility = if (layout == WatermarkLayout.SINGLE) View.VISIBLE else View.GONE
            schedulePreview()
        }

        b.cgPreset.setOnCheckedStateChangeListener { _, ids ->
            when (ids.firstOrNull()) {
                R.id.chipSparse -> {
                    b.sliderHGap.value = WatermarkConfig.SPARSE.first
                    b.sliderVGap.value = WatermarkConfig.SPARSE.second
                }
                R.id.chipDense -> {
                    b.sliderHGap.value = WatermarkConfig.DENSE.first
                    b.sliderVGap.value = WatermarkConfig.DENSE.second
                }
                R.id.chipMedium -> {
                    b.sliderHGap.value = WatermarkConfig.MEDIUM.first
                    b.sliderVGap.value = WatermarkConfig.MEDIUM.second
                }
            }
            updateGapLabel()
            schedulePreview()
        }

        b.sliderHGap.addOnChangeListener { _, _, _ ->
            updateGapLabel()
            syncOffsetRanges()
            schedulePreview()
        }
        b.sliderVGap.addOnChangeListener { _, _, _ ->
            updateGapLabel()
            syncOffsetRanges()
            schedulePreview()
        }

        // 平铺偏移：整块图案水平/垂直平移（错位排列用）
        b.sliderOffsetH.addOnChangeListener { _, _, _ -> updateOffsetLabel(); schedulePreview() }
        b.sliderOffsetV.addOnChangeListener { _, _, _ -> updateOffsetLabel(); schedulePreview() }
        b.sliderPosX.addOnChangeListener { _, _, _ -> updatePosLabel(); schedulePreview() }
        b.sliderPosY.addOnChangeListener { _, _, _ -> updatePosLabel(); schedulePreview() }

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
            schedulePreview()
        }
        b.etFrom.addTextChangedListener(simpleWatcher { schedulePreview() })
        b.etTo.addTextChangedListener(simpleWatcher { schedulePreview() })
        // 聚焦即全选：用户想改范围时不用先删旧数字
        listOf(b.etFrom, b.etTo).forEach { et ->
            et.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) (v as android.widget.EditText).selectAll()
            }
        }

        // 「清除」：把预览页上的水印叠加清掉（参数保留，改任意参数可重新预览）
        b.btnPreview.setOnClickListener { clearPreviewWatermark() }
        b.btnExport.setOnClickListener { export() }
    }

    /** 文字与图片的「水印大小」含义不同，切换类型时换范围与默认值 */
    private fun applySizeRangeForKind() {
        val s = b.sliderSize
        // 先落到两个范围都合法的值，避免设置范围时越界
        s.value = 6.5f
        if (kind == WatermarkKind.TEXT) {
            s.valueFrom = WatermarkConfig.MIN_TEXT_PCT
            s.valueTo = WatermarkConfig.MAX_TEXT_PCT
            s.stepSize = 0.5f
            s.value = 6.5f
        } else {
            s.valueFrom = WatermarkConfig.MIN_IMAGE_PCT
            s.valueTo = WatermarkConfig.MAX_IMAGE_PCT
            s.stepSize = 1f
            s.value = 30f
        }
        updateSizeLabel()
    }

    /**
     * 「水印大小」标签：
     * - 文字：占页高 %，同时给出换算后的 pt / mm
     * - 图片：占页宽 %，同时给出宽度 mm
     */
    private fun updateSizeLabel() {
        val pct = b.sliderSize.value
        b.tvSizeLabel.text = when (kind) {
            WatermarkKind.TEXT -> {
                val pt = pageH * pct / 100f
                val mm = pt * 0.3528f
                "水印大小 ${fmt(pct)}%（≈ ${pt.toInt()} pt / ${fmt(mm)} mm 字高）"
            }
            WatermarkKind.IMAGE -> {
                val mm = pageW * pct / 100f * 0.3528f
                "水印大小 ${fmt(pct)}%（≈ ${fmt(mm)} mm 宽）"
            }
        }
    }

    private fun fmt(v: Float): String =
        if (kotlin.math.abs(v - v.toInt()) < 0.05f) v.toInt().toString()
        else String.format(java.util.Locale.US, "%.1f", v)
    private fun updateGapLabel() {
        b.tvGapLabel.text =
            "水平间距 ${b.sliderHGap.value.toInt()} pt　垂直间距 ${b.sliderVGap.value.toInt()} pt"
    }

    /** 偏移不得超过对应方向的间距，否则图案会重叠 */
    private fun syncOffsetRanges() {
        val hGap = b.sliderHGap.value
        val vGap = b.sliderVGap.value
        if (b.sliderOffsetH.value > hGap) b.sliderOffsetH.value = hGap
        b.sliderOffsetH.valueTo = hGap
        if (b.sliderOffsetV.value > vGap) b.sliderOffsetV.value = vGap
        b.sliderOffsetV.valueTo = vGap
        updateOffsetLabel()
    }

    private fun updateOffsetLabel() {
        b.tvOffsetLabel.text =
            "平铺偏移 水平 ${b.sliderOffsetH.value.toInt()} pt　垂直 ${b.sliderOffsetV.value.toInt()} pt"
    }
    private fun updatePosLabel() {
        b.tvPosLabel.text =
            "位置 水平 ${b.sliderPosX.value.toInt()}%　垂直 ${b.sliderPosY.value.toInt()}%"
    }

    // ---------------------------------------------------------------- 调色板

    private fun buildPalette() {
        val d = resources.displayMetrics.density
        b.colorRow.removeAllViews()
        palette.forEach { color ->
            val v = TextView(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    (30 * d).toInt(), (30 * d).toInt(),
                ).apply { marginEnd = (6 * d).toInt() }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color)
                    setStroke((if (color == currentColor) 3 else 1) * d.toInt(), 0xFF888888.toInt())
                }
                isClickable = true
                setOnClickListener {
                    currentColor = color
                    buildPalette()
                    schedulePreview()
                }
            }
            b.colorRow.addView(v)
        }
    }

    /** 清除预览页上的水印（不动已填的参数，方便对比原页效果） */
    private fun clearPreviewWatermark() {
        previewJob?.cancel()
        b.preview.setConfig(null, null)
        toast("已清除页面上的水印预览，调整任意参数可重新显示")
    }
    // ---------------------------------------------------------------- 配置

    private fun buildConfig(): WatermarkConfig {
        val family = when (b.cgFont.checkedChipId) {
            R.id.chipFontSong -> FontProvider.Family.SERIF
            else -> FontProvider.Family.SANS
        }
        val weight = if (b.cgFont.checkedChipId == R.id.chipFontHeiBold) 700 else 400

        val selection = if (b.cgRange.checkedChipId == R.id.chipRange) {
            val from = b.etFrom.text?.toString()?.toIntOrNull() ?: 1
            val to = b.etTo.text?.toString()?.toIntOrNull() ?: pageCount
            PageSelection.Range(from, to)
        } else {
            PageSelection.All
        }

        return WatermarkConfig(
            kind = kind,
            text = b.etText.text?.toString().orEmpty(),
            family = family,
            weight = weight,
            sizePct = b.sliderSize.value,
            colorArgb = currentColor,
            imageFile = imageFile,
            alpha = b.sliderAlpha.value / 100f,
            rotationDeg = b.sliderRotation.value,
            layout = layout,
            hGapPt = b.sliderHGap.value,
            vGapPt = b.sliderVGap.value,
            hOffsetPt = b.sliderOffsetH.value,
            vOffsetPt = b.sliderOffsetV.value,
            centerXNorm = b.sliderPosX.value / 100f,
            centerYNorm = b.sliderPosY.value / 100f,
            selection = selection,
        ).normalized()
    }

    // ---------------------------------------------------------------- 预览

    private fun schedulePreview(delayMs: Long = 150) {
        previewJob?.cancel()
        previewJob = lifecycleScope.launch {
            if (delayMs > 0) delay(delayMs)
            val file = sourceFile ?: return@launch
            val rend = renderer ?: return@launch
            val cfg = buildConfig()
            val pageIndex = (cfg.selection.resolve(pageCount).firstOrNull() ?: 0)
                .coerceIn(0, pageCount - 1)

            val bmp = withContext(Dispatchers.IO) { rend.render(pageIndex, 1600, 1600) }
            if (bmp == null) return@launch

            // 页面尺寸：用渲染比例反推（pageW/pageH 只在首次渲染时确定）
            val (wPt, hPt) = pageSizeBytes(file, pageIndex)
            pageW = wPt
            pageH = hPt
            b.preview.setPage(bmp, pageW, pageH)
            b.preview.setConfig(cfg, imageBitmap)
            b.tvPreviewHint.visibility = View.GONE
            updateSizeLabel()
        }
    }

    /** 用 PDFBox 读单页尺寸（仅首次需要，缓存起来即可） */
    private var sizeCache: Map<Int, Pair<Float, Float>> = emptyMap()

    private suspend fun pageSizeBytes(file: File, index: Int): Pair<Float, Float> =
        withContext(Dispatchers.IO) {
            sizeCache[index] ?: run {
                val r = runCatching {
                    com.tom_roush.pdfbox.pdmodel.PDDocument.load(file).use { doc ->
                        val box = doc.getPage(index).mediaBox
                        // 考虑 /Rotate
                        val rot = ((doc.getPage(index).rotation % 360) + 360) % 360
                        val w = if (rot == 90 || rot == 270) box.height else box.width
                        val h = if (rot == 90 || rot == 270) box.width else box.height
                        w to h
                    }
                }.getOrElse { 595.28f to 841.89f }
                sizeCache = sizeCache + (index to r)
                r
            }
        }

    // ---------------------------------------------------------------- 导出

    private fun export() {
        val file = sourceFile ?: return toast("请先选择 PDF")
        if (kind == WatermarkKind.TEXT && b.etText.text.isNullOrBlank()) {
            return toast("请输入水印文字")
        }
        if (kind == WatermarkKind.IMAGE && imageFile == null) {
            return toast("请先选择水印图片")
        }

        val base = sourceName.removeSuffix(".pdf").removeSuffix(".PDF").ifBlank { "文件" }
        WmSaveHelper.askSaveMode(
            activity = this,
            fileAccess = fileAccess,
            sourceUri = sourceUri,
            onSaveAs = {
                pendingOverwrite = false
                createDoc.launch("${base}_水印.pdf")
            },
            onOverwrite = { srcUri ->
                pendingOverwrite = true
                // 覆盖不走 SAF：直接处理并写回原文件
                runExport(work = null, target = srcUri, overwrite = true)
            },
        )
    }

    private fun doExport(target: Uri) {
        runExport(work = target, target = target, overwrite = false)
    }

    /**
     * 统一导出：先生成到临时文件，再按「另存 / 覆盖」写入。
     *
     * @param work   仅作为占位参数（保留旧签名语义）
     * @param target 另存时的目标 URI；覆盖时为原文件 URI
     * @param overwrite 是否覆盖
     */
    private fun runExport(work: Uri?, target: Uri, overwrite: Boolean) {
        val src = sourceFile ?: return toast("源文件丢失")
        val cfg = buildConfig()
        b.btnExport.isEnabled = false
        b.btnExport.text = if (overwrite) "正在覆盖…" else "正在导出…"

        lifecycleScope.launch {
            val tmp = File(fileAccess.cacheDir, "wm_${System.currentTimeMillis()}.pdf")
            val result = withContext(Dispatchers.IO) {
                try {
                    val mem = MemoryProfile.pick(
                        totalBytes = src.length(),
                        scratchDir = fileAccess.scratchDir,
                        mode = SettingsStore.memoryMode,
                        scratchLimit = SettingsStore.scratchLimit,
                    )
                    val r = WatermarkEngine.apply(this@WatermarkActivity, src, tmp, cfg, mem)
                    if (!r.ok) return@withContext WatermarkEngine.Result(false, message = r.message)
                    val saved = WmSaveHelper.write(
                        activity = this@WatermarkActivity,
                        fileAccess = fileAccess,
                        work = tmp,
                        targetUri = target,
                        overwrite = overwrite,
                        expectedPages = pageCount,
                    )
                    if (!saved.ok) {
                        WatermarkEngine.Result(false, message = saved.message)
                    } else {
                        WatermarkEngine.Result(true, r.pagesTouched)
                    }
                } catch (e: Throwable) {
                    WatermarkEngine.Result(false, message = e.message ?: "写入失败")
                } finally {
                    runCatching { tmp.delete() }
                }
            }
            b.btnExport.isEnabled = true
            b.btnExport.text = "导出"

            if (result.ok) {
                WmSaveHelper.showDone(
                    activity = this@WatermarkActivity,
                    title = if (overwrite) "水印已添加（已覆盖原文件）" else "水印已添加",
                    message = "已处理 ${result.pagesTouched} 页。\n\n" +
                        "注意：水印已写入页面内容，只能用「去水印」功能处理已知文字的水印。",
                    previewUri = target,
                    previewTitle = "水印结果",
                )
            } else {
                AlertDialog.Builder(this@WatermarkActivity)
                    .setTitle("导出失败")
                    .setMessage(result.message ?: "未知错误")
                    .setPositiveButton("确定", null)
                    .show()
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun simpleWatcher(onChange: () -> Unit) = object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = onChange()
        override fun afterTextChanged(s: android.text.Editable?) = Unit
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}