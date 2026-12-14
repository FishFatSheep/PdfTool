package com.angler.pdftool.ui.batch

import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.angler.pdftool.R
import com.angler.pdftool.core.batch.BatchConfig
import com.angler.pdftool.core.batch.BatchItem
import com.angler.pdftool.core.batch.BatchMemoryEstimator
import com.angler.pdftool.core.batch.BatchMemoryPolicy
import com.angler.pdftool.core.batch.BatchNaming
import com.angler.pdftool.core.batch.BatchOp
import com.angler.pdftool.core.batch.BatchOutput
import com.angler.pdftool.core.batch.BatchRunner
import com.angler.pdftool.core.batch.BatchSpeed
import com.angler.pdftool.core.batch.BatchStatus
import com.angler.pdftool.core.batch.MemoryBudgetKind
import com.angler.pdftool.core.batch.MemoryEstimate
import com.angler.pdftool.core.batch.PasswordStrategy
import com.angler.pdftool.core.batch.RiskLevel
import com.angler.pdftool.core.font.FontProvider
import com.angler.pdftool.core.image.ImageDecoder
import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.core.pdf.MemoryProfile
import com.angler.pdftool.ui.common.PdfPasswordDialogs
import com.angler.pdftool.core.pdf.PdfOpen
import com.angler.pdftool.core.pdf.PdfError
import com.angler.pdftool.core.pdf.PdfPageRenderer
import com.angler.pdftool.core.security.PdfSecurity
import com.angler.pdftool.core.settings.MemoryMode
import com.angler.pdftool.core.settings.SettingsStore
import com.angler.pdftool.core.watermark.PageSelection
import com.angler.pdftool.core.watermark.WatermarkConfig
import com.angler.pdftool.core.watermark.WatermarkEngine
import com.angler.pdftool.core.watermark.WatermarkKind
import com.angler.pdftool.core.watermark.WatermarkLayout
import com.angler.pdftool.core.watermark.WatermarkRemover
import com.angler.pdftool.core.watermark.WatermarkScanner
import com.angler.pdftool.databinding.ActivityBatchBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

/**
 * 批量处理：同一配置应用到多个 PDF。
 *
 * 串行执行 + 批次前内存评估 + 运行期守护（方案 v2）。
 */
class BatchActivity : AppCompatActivity() {

    private lateinit var b: ActivityBatchBinding
    private lateinit var fileAccess: FileAccess

    private val items = mutableListOf<BatchItem>()
    private var op = BatchOp.WATERMARK
    private var outTreeUri: Uri? = null
    private var output: BatchOutput? = null

    private var budgetKind = MemoryBudgetKind.AUTO
    private var speed = BatchSpeed.SLOW

    private var runJob: Job? = null
    private var running = false

    // 加水印参数
    private var wmKind = WatermarkKind.TEXT
    private var wmImageFile: File? = null
    private var wmImageBitmap: android.graphics.Bitmap? = null
    private var wmColor = 0xFF909090.toInt()
    private val wmPalette = intArrayOf(
        0xFF000000.toInt(), 0xFF909090.toInt(), 0xFFE53935.toInt(), 0xFFFB8C00.toInt(),
        0xFF1E88E5.toInt(), 0xFF43A047.toInt(), 0xFF8E24AA.toInt(), 0xFFFFFFFF.toInt(),
    )

    /** ASK_EACH 模式下记住的密码 */
    private var rememberedPwd: String? = null

    /** 加密文件数量（预检结果） */
    private var lockedCount = 0
    private var brokenCount = 0
    private var preflightJob: Job? = null

    // 加水印预览
    private var previewRenderer: PdfPageRenderer? = null
    private var previewKey: String? = null
    private var previewJob: Job? = null

    private val pickFiles = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> if (uris.isNotEmpty()) addFiles(uris) }

    private val pickWmImage = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) loadWmImage(uri) }

    private val pickDir = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { tree ->
        if (tree != null) {
            SettingsStore.lastOutTreeUri = tree.toString()
            runCatching {
                contentResolver.takePersistableUriPermission(
                    tree,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            setOutDir(tree)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityBatchBinding.inflate(layoutInflater)
        setContentView(b.root)
        supportActionBar?.title = "批量处理"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        fileAccess = FileAccess(this)

        b.btnOpWatermark.isChecked = true
        b.btnWmTile.isChecked = true
        b.chipBudgetAuto.isChecked = true
        b.chipSpeedSlow.isChecked = true
        b.btnWmKindText.isChecked = true
        b.etSuffix.setText(BatchNaming.defaultSuffix(op))

        buildColorRow()
        setupListeners()
        applyWmKindUi()
        updateWmGapLabel()
        updateWmOffsetLabel()

        // 恢复上次输出目录
        val last = SettingsStore.lastOutTreeUri
        if (last != null) {
            val uri = Uri.parse(last)
            if (BatchOutput(this, uri).valid) setOutDir(uri)
        }
        updateEstimate()
        updatePwdGroupVisibility()
    }

    override fun onSupportNavigateUp(): Boolean {
        if (running) {
            confirmQuit()
            return true
        }
        finish()
        return true
    }

    override fun onDestroy() {
        super.onDestroy()
        runJob?.cancel()
        previewJob?.cancel()
        runCatching { previewRenderer?.close() }
        runCatching { wmImageBitmap?.recycle() }
    }

    // ---------------------------------------------------------------- 监听

    private fun setupListeners() {
        b.tgOp.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            op = when (id) {
                R.id.btnOpRemove -> BatchOp.REMOVE_WATERMARK
                R.id.btnOpDecrypt -> BatchOp.DECRYPT
                R.id.btnOpEncrypt -> BatchOp.ENCRYPT
                else -> BatchOp.WATERMARK
            }
            b.groupWm.visibility = if (op == BatchOp.WATERMARK) View.VISIBLE else View.GONE
            b.groupRm.visibility = if (op == BatchOp.REMOVE_WATERMARK) View.VISIBLE else View.GONE
            b.groupEnc.visibility = if (op == BatchOp.ENCRYPT) View.VISIBLE else View.GONE
            updatePwdGroupVisibility()
            updatePreviewVisibility()
            b.etSuffix.setText(BatchNaming.defaultSuffix(op))
            rebuildPeaks()
            updateEstimate()
            schedulePreview()
        }

        b.btnPickFiles.setOnClickListener {
            pickFiles.launch(arrayOf("application/pdf", "application/octet-stream", "*/*"))
        }
        b.btnPickDir.setOnClickListener { pickDir.launch(null) }

        // 加水印参数
        // 水印类型：文字 / 图片
        b.tgWmKind.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            wmKind = if (id == R.id.btnWmKindImage) WatermarkKind.IMAGE else WatermarkKind.TEXT
            applyWmKindUi()
            schedulePreview()
        }
        b.btnWmPickImage.setOnClickListener { pickWmImage.launch(arrayOf("image/*")) }

        // 平铺间距 / 偏移
        b.sliderWmHGap.addOnChangeListener { _, _, _ -> updateWmGapLabel(); syncWmOffsetRanges(); schedulePreview() }
        b.sliderWmVGap.addOnChangeListener { _, _, _ -> updateWmGapLabel(); syncWmOffsetRanges(); schedulePreview() }
        b.sliderWmOffsetH.addOnChangeListener { _, _, _ -> updateWmOffsetLabel(); schedulePreview() }
        b.sliderWmOffsetV.addOnChangeListener { _, _, _ -> updateWmOffsetLabel(); schedulePreview() }
        b.cgWmPreset.setOnCheckedStateChangeListener { _, ids ->
            when (ids.firstOrNull()) {
                R.id.chipWmSparse -> {
                    b.sliderWmHGap.value = WatermarkConfig.SPARSE.first
                    b.sliderWmVGap.value = WatermarkConfig.SPARSE.second
                }
                R.id.chipWmDense -> {
                    b.sliderWmHGap.value = WatermarkConfig.DENSE.first
                    b.sliderWmVGap.value = WatermarkConfig.DENSE.second
                }
                R.id.chipWmMedium -> {
                    b.sliderWmHGap.value = WatermarkConfig.MEDIUM.first
                    b.sliderWmVGap.value = WatermarkConfig.MEDIUM.second
                }
            }
            updateWmGapLabel()
            syncWmOffsetRanges()
            schedulePreview()
        }

        b.sliderWmSize.addOnChangeListener { _, v, _ ->
            b.tvWmSizeLabel.text = "水印大小 ${fmt(v)}%（按页高）"
            schedulePreview()
        }
        b.sliderWmAlpha.addOnChangeListener { _, v, _ ->
            b.tvWmAlphaLabel.text = "透明度 ${v.toInt()}%"
            schedulePreview()
        }
        b.sliderWmAngle.addOnChangeListener { _, v, _ ->
            b.tvWmAngleLabel.text = "角度 ${v.toInt()}°"
            schedulePreview()
        }
        b.etWmText.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b2: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b2: Int, c: Int) = schedulePreview()
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        b.tgWmLayout.addOnButtonCheckedListener { _, _, checked ->
            if (!checked) return@addOnButtonCheckedListener
            b.groupWmTile.visibility = if (b.btnWmSingle.isChecked) View.GONE else View.VISIBLE
            schedulePreview()
        }

        // 去水印
        b.cgRmMode.setOnCheckedStateChangeListener { _, ids ->
            val byText = ids.firstOrNull() == R.id.chipRmText
            b.tilRmText.visibility = if (byText) View.VISIBLE else View.GONE
        }

        // 密码策略（所有操作共用）
        b.rgPwd.setOnCheckedChangeListener { _, id ->
            b.tilDecPwd.visibility = if (id == R.id.rbUnified) View.VISIBLE else View.GONE
        }

        // 内存预算 / 策略
        b.cgBudget.setOnCheckedStateChangeListener { _, ids ->
            budgetKind = when (ids.firstOrNull()) {
                R.id.chipBudget128 -> MemoryBudgetKind.MB128
                R.id.chipBudget256 -> MemoryBudgetKind.MB256
                R.id.chipBudget512 -> MemoryBudgetKind.MB512
                else -> MemoryBudgetKind.AUTO
            }
            updateEstimate()
        }
        b.cgSpeed.setOnCheckedStateChangeListener { _, ids ->
            speed = if (ids.firstOrNull() == R.id.chipSpeedFull) BatchSpeed.FULL else BatchSpeed.SLOW
            updateEstimate()
        }

        b.btnStart.setOnClickListener { startBatch() }
        b.btnCancel.setOnClickListener { cancelBatch() }
        b.btnRetry.setOnClickListener { retryFailed() }
        b.btnOpenDir.setOnClickListener {
            if (output?.openInFileManager() != true) toast("无法直接打开目录，请用文件管理器查看")
        }
    }

    // ---------------------------------------------------------------- 文件

    private fun addFiles(uris: List<Uri>) {
        var skipped = 0
        uris.forEach { uri ->
            if (items.any { it.uri == uri }) return@forEach
            val meta = fileAccess.queryMeta(uri)
            if (meta == null) {
                skipped++
                return@forEach
            }
            items += BatchItem(
                uri = uri,
                displayName = meta.displayName,
                sizeBytes = meta.size,
                estimatedPeakBytes = BatchMemoryEstimator.peakBytes(meta.size, op),
            )
        }
        if (skipped > 0) toast("有 $skipped 个文件读取失败，已忽略")
        refreshFiles()
        updateEstimate()
        schedulePreview()
        runPreflight()
    }

    /** 操作类型变了，重算每个文件的峰值 */
    private fun rebuildPeaks() {
        items.forEachIndexed { i, item ->
            items[i] = item.copy(estimatedPeakBytes = BatchMemoryEstimator.peakBytes(item.sizeBytes, op))
        }
        refreshFiles()
    }

    private fun refreshFiles() {
        b.boxFiles.removeAllViews()
        b.tvFileCount.text = if (items.isEmpty()) "未选择" else "${items.size} 个文件"

        items.forEachIndexed { index, item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, (6 * resources.displayMetrics.density).toInt(), 0, 0)
            }
            val name = TextView(this).apply {
                text = item.displayName
                textSize = 12.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val size = TextView(this).apply {
                text = BatchMemoryEstimator.describeBytes(item.sizeBytes)
                textSize = 11f
                setTextColor(0xFF777777.toInt())
            }
            val remove = TextView(this).apply {
                text = "✕"
                textSize = 14f
                setPadding((10 * resources.displayMetrics.density).toInt(), 0, (4 * resources.displayMetrics.density).toInt(), 0)
                isClickable = true
                setOnClickListener {
                    items.removeAt(index)
                    refreshFiles()
                    updateEstimate()
                    schedulePreview()
                    runPreflight()
                }
            }
            row.addView(name)
            row.addView(size)
            row.addView(remove)
            b.boxFiles.addView(row)
        }
    }

    private fun setOutDir(uri: Uri) {
        outTreeUri = uri
        output = BatchOutput(this, uri)
        b.tvOutDir.text = output?.displayName ?: "已选目录"
    }

    // ---------------------------------------------------------------- 水印类型与平铺参数

    private fun loadWmImage(uri: Uri) {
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
                    runCatching { wmImageBitmap?.recycle() }
                    wmImageFile = f
                    wmImageBitmap = bmp
                    b.tvWmImageName.text = f.name
                    schedulePreview()
                },
                onFailure = { e -> toast("图片读取失败：${e.message}") },
            )
        }
    }

    /** 文字/图片两种模式的控件可见性与大小含义切换 */
    private fun applyWmKindUi() {
        val image = wmKind == WatermarkKind.IMAGE
        b.tilWmText.visibility = if (image) View.GONE else View.VISIBLE
        b.boxWmColor.visibility = if (image) View.GONE else View.VISIBLE
        b.groupWmImage.visibility = if (image) View.VISIBLE else View.GONE

        val slider = b.sliderWmSize
        slider.value = if (image) 30f else 6.5f
        if (image) {
            slider.valueFrom = WatermarkConfig.MIN_IMAGE_PCT
            slider.valueTo = WatermarkConfig.MAX_IMAGE_PCT
            slider.stepSize = 1f
        } else {
            slider.valueFrom = WatermarkConfig.MIN_TEXT_PCT
            slider.valueTo = WatermarkConfig.MAX_TEXT_PCT
            slider.stepSize = 0.5f
        }
        b.tvWmSizeLabel.text = if (image) "水印大小 30%（占页宽）" else "水印大小 6.5%（占页高）"
    }

    private fun updateWmGapLabel() {
        b.tvWmGapLabel.text =
            "水平间距 ${b.sliderWmHGap.value.toInt()} pt　垂直间距 ${b.sliderWmVGap.value.toInt()} pt"
    }

    private fun updateWmOffsetLabel() {
        b.tvWmOffsetLabel.text =
            "平铺偏移 水平 ${b.sliderWmOffsetH.value.toInt()} pt　垂直 ${b.sliderWmOffsetV.value.toInt()} pt"
    }

    /** 偏移不得超过对应方向间距 */
    private fun syncWmOffsetRanges() {
        val hGap = b.sliderWmHGap.value
        val vGap = b.sliderWmVGap.value
        if (b.sliderWmOffsetH.value > hGap) b.sliderWmOffsetH.value = hGap
        b.sliderWmOffsetH.valueTo = hGap
        if (b.sliderWmOffsetV.value > vGap) b.sliderWmOffsetV.value = vGap
        b.sliderWmOffsetV.valueTo = vGap
        updateWmOffsetLabel()
    }
    // ---------------------------------------------------------------- 加水印预览

    /** 预览区只在「加水印」时显示 */
    private fun updatePreviewVisibility() {
        val show = op == BatchOp.WATERMARK
        b.previewBox.visibility = if (show) View.VISIBLE else View.GONE
        b.tvPreviewSource.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) {
            previewJob?.cancel()
            runCatching { previewRenderer?.close() }
            previewRenderer = null
            previewKey = null
        }
    }

    /** 用第一个已选文件的第一页预览当前水印参数 */
    private fun schedulePreview() {
        if (op != BatchOp.WATERMARK) return
        val first = items.firstOrNull()
        if (first == null) {
            previewJob?.cancel()
            b.tvPreviewHint.visibility = View.VISIBLE
            b.tvPreviewHint.text = "选择文件后在这里预览水印效果"
            b.tvPreviewSource.text = "预览：—"
            b.preview.setConfig(null, null)
            return
        }

        previewJob?.cancel()
        previewJob = lifecycleScope.launch {
            val cfg = (buildConfig() as? BatchConfig.Watermark)?.config
            val key = first.uri.toString()

            val file = withContext(Dispatchers.IO) {
                runCatching { fileAccess.copyToCache(first.uri) }.getOrNull()
            } ?: return@launch

            if (previewKey != key || previewRenderer == null) {
                runCatching { previewRenderer?.close() }
                previewRenderer = withContext(Dispatchers.IO) {
                    runCatching { PdfPageRenderer(file) }.getOrNull()
                }
                previewKey = key
            }
            val rend = previewRenderer
            if (rend == null) {
                b.tvPreviewHint.visibility = View.VISIBLE
                b.tvPreviewHint.text = "该文件无法预览（可能已加密或损坏）"
                b.tvPreviewSource.text = "预览：${first.displayName}"
                return@launch
            }

            val size = withContext(Dispatchers.IO) {
                runCatching {
                    com.tom_roush.pdfbox.pdmodel.PDDocument.load(file).use { doc ->
                        val page = doc.getPage(0)
                        val box = page.mediaBox
                        val rot = ((page.rotation % 360) + 360) % 360
                        val w = if (rot == 90 || rot == 270) box.height else box.width
                        val h = if (rot == 90 || rot == 270) box.width else box.height
                        w to h
                    }
                }.getOrElse { 595.28f to 841.89f }
            }

            // 加密文件不尝试预览（PdfRenderer 会直接抛 SecurityException）
            if (first.locked) {
                b.tvPreviewHint.visibility = View.VISIBLE
                b.tvPreviewHint.text = "该文件需要密码，无法预览"
                b.tvPreviewSource.text = "预览：${first.displayName}"
                return@launch
            }

            val bmp = withContext(Dispatchers.IO) {
                runCatching { rend.render(0, 1200, 1200) }.getOrNull()
            } ?: run {
                b.tvPreviewHint.visibility = View.VISIBLE
                b.tvPreviewHint.text = "该文件无法预览（可能已加密或损坏）"
                b.tvPreviewSource.text = "预览：${first.displayName}"
                return@launch
            }

            b.preview.setPage(bmp, size.first, size.second)
            b.preview.setConfig(cfg, wmImageBitmap)
            b.tvPreviewHint.visibility = View.GONE
            b.tvPreviewSource.text = "预览：${first.displayName} 第 1 页（共 ${items.size} 个文件）"
        }
    }
    // ---------------------------------------------------------------- 评估

    private fun currentEstimate(): MemoryEstimate {
        val avail = BatchMemoryEstimator.readAvailableBytes(this)
        return BatchMemoryEstimator.estimate(
            sizes = items.map { it.sizeBytes },
            op = op,
            availableBytes = avail,
            speed = speed,
        )
    }

    private fun updateEstimate() {
        if (items.isEmpty()) {
            b.tvEstimate.text = "选择文件后显示评估"
            return
        }
        val e = currentEstimate()
        val budget = budgetKind.bytes(e.availableBytes)
        val riskText = when (e.risk) {
            RiskLevel.SAFE -> "✅ 安全"
            RiskLevel.HIGH -> "⚠️ 偏高"
            RiskLevel.DANGER -> "⛔ 危险"
        }
        b.tvEstimate.text = buildString {
            append("文件 ${e.fileCount} 个 · 合计 ${BatchMemoryEstimator.describeBytes(e.totalBytes)}\n")
            append("最大文件 ${BatchMemoryEstimator.describeBytes(e.maxFileBytes)}\n")
            append("预计单文件峰值 ≈ ${BatchMemoryEstimator.describeBytes(e.maxPeakBytes)}\n")
            append("设备可用内存 ≈ ${BatchMemoryEstimator.describeBytes(e.availableBytes)}\n")
            append("单文件上限 ${BatchMemoryEstimator.describeBytes(budget)}")
            val over = items.count { it.estimatedPeakBytes > budget }
            if (over > 0) append("（$over 个文件将被跳过）")
            append('\n')
            if (lockedCount > 0) {
                append("其中 $lockedCount 个需要打开密码")
                if (brokenCount > 0) append(" · $brokenCount 个可能已损坏")
                append('\n')
            }
            append("预计耗时 ${e.secondsFrom}–${e.secondsTo} 秒 · $riskText")
        }
    }

    // ---------------------------------------------------------------- 密码预检与策略

    /** 当前是否需要「统一密码」输入框 */
    private fun needPasswordInput(): Boolean = when (op) {
        BatchOp.DECRYPT -> lockedCount > 0 || b.rgPwd.checkedRadioButtonId == R.id.rbUnified
        else -> lockedCount > 0 && b.rgPwd.checkedRadioButtonId == R.id.rbUnified
    }

    private fun updatePwdGroupVisibility() {
        val show = when (op) {
            BatchOp.DECRYPT -> lockedCount > 0 || true // 解密始终显示
            else -> lockedCount > 0
        }
        b.groupPwd.visibility = if (show) View.VISIBLE else View.GONE
        b.tilDecPwd.visibility =
            if (b.rgPwd.checkedRadioButtonId == R.id.rbUnified) View.VISIBLE else View.GONE
    }

    private fun currentStrategy(): PasswordStrategy = when (b.rgPwd.checkedRadioButtonId) {
        R.id.rbAskEach -> PasswordStrategy.ASK_EACH
        R.id.rbSkipLocked -> PasswordStrategy.SKIP_LOCKED
        else -> PasswordStrategy.UNIFIED
    }

    /** 预检：探测每个文件是否需要密码 / 是否损坏 */
    private fun runPreflight() {
        preflightJob?.cancel()
        if (items.isEmpty()) {
            lockedCount = 0
            brokenCount = 0
            updatePwdGroupVisibility()
            return
        }
        val snapshot = items.map { it.uri to it.sizeBytes }
        preflightJob = lifecycleScope.launch {
            val states = withContext(Dispatchers.IO) {
                snapshot.map { (uri, size) ->
                    runCatching {
                        val f = fileAccess.copyToCache(uri)
                        PdfOpen.probe(f)
                    }.getOrDefault(PdfOpen.LockState.BROKEN) to size
                }
            }
            if (isFinishing || isDestroyed) return@launch
            var locked = 0
            var broken = 0
            items.forEachIndexed { i, item ->
                val (state, _) = states.getOrNull(i) ?: (PdfOpen.LockState.OK to item.sizeBytes)
                val isLocked = state == PdfOpen.LockState.NEED_PASSWORD
                val isBroken = state == PdfOpen.LockState.BROKEN
                if (isLocked) locked++
                if (isBroken) broken++
                items[i] = item.copy(locked = isLocked, broken = isBroken)
            }
            lockedCount = locked
            brokenCount = broken
            updatePwdGroupVisibility()
            updateEstimate()
            schedulePreview()
        }
    }

    /** 按策略取密码；跳过时抛 SkipException */
    private suspend fun resolvePassword(item: BatchItem): String? {
        if (!item.locked) return null
        return when (currentStrategy()) {
            PasswordStrategy.SKIP_LOCKED -> throw BatchRunner.SkipException(PdfError.HINT_SKIPPED_LOCKED)
            PasswordStrategy.UNIFIED -> {
                val p = b.etDecPwd.text?.toString().orEmpty()
                if (p.isEmpty()) throw BatchRunner.SkipException("未填写统一密码，已跳过")
                p
            }
            PasswordStrategy.ASK_EACH ->
                PdfPasswordDialogs.askPassword(this, item.displayName, rememberedPwd)
                    ?.also { rememberedPwd = it }
                    ?: throw BatchRunner.SkipException("未输入密码，已跳过")
        }
    }
    // ---------------------------------------------------------------- 开始

    private fun startBatch() {
        if (running) return
        if (items.isEmpty()) return toast("请先选择 PDF")
        if (output?.valid != true) {
            toast("请先选择输出目录（并授予写入权限）")
            pickDir.launch(null)
            return
        }
        if (!validateConfig()) return

        val e = currentEstimate()
        if (e.risk == RiskLevel.SAFE) {
            runBatch(BatchRunner.pendingIndices(items))
            return
        }

        // 超出预期：三选一
        AlertDialog.Builder(this)
            .setTitle(if (e.risk == RiskLevel.DANGER) "⛔ 内存可能不够" else "⚠️ 内存偏紧")
            .setMessage(
                "最大文件：${BatchMemoryEstimator.describeBytes(e.maxFileBytes)}\n" +
                    "预计峰值：约 ${BatchMemoryEstimator.describeBytes(e.maxPeakBytes)}\n" +
                    "当前可用：约 ${BatchMemoryEstimator.describeBytes(e.availableBytes)}\n\n" +
                    "建议采取以下任一措施：",
            )
            .setPositiveButton("减少文件") { _, _ ->
                toast("请点文件右侧 ✕ 移除过大文件，或重新选择")
            }
            .setNeutralButton("设内存上限") { _, _ ->
                b.cgBudget.findViewWithTag<View>("hint")?.requestFocus()
                AlertDialog.Builder(this)
                    .setTitle("选择单文件内存上限")
                    .setItems(MemoryBudgetKind.entries.map { it.label }.toTypedArray()) { _, which ->
                        budgetKind = MemoryBudgetKind.entries[which]
                        when (budgetKind) {
                            MemoryBudgetKind.AUTO -> b.chipBudgetAuto.isChecked = true
                            MemoryBudgetKind.MB128 -> b.chipBudget128.isChecked = true
                            MemoryBudgetKind.MB256 -> b.chipBudget256.isChecked = true
                            MemoryBudgetKind.MB512 -> b.chipBudget512.isChecked = true
                        }
                        updateEstimate()
                        toast("已设为 ${budgetKind.label}，超出上限的文件会被跳过")
                    }
                    .show()
            }
            .setNegativeButton("降低速度继续") { _, _ ->
                speed = BatchSpeed.SLOW
                b.chipSpeedSlow.isChecked = true
                updateEstimate()
                runBatch(BatchRunner.pendingIndices(items))
            }
            .show()
    }

    private fun validateConfig(): Boolean {
        return when (op) {
            BatchOp.WATERMARK -> {
                if (wmKind == WatermarkKind.IMAGE) {
                    if (wmImageFile == null) {
                        toast("请先选择水印图片"); false
                    } else true
                } else if (b.etWmText.text.isNullOrBlank()) {
                    toast("请输入水印文字"); false
                } else true
            }
            BatchOp.REMOVE_WATERMARK -> {
                val byText = b.cgRmMode.checkedChipId == R.id.chipRmText
                if (byText && b.etRmText.text.isNullOrBlank()) {
                    toast("请输入要删除的水印文字"); false
                } else true
            }
            BatchOp.DECRYPT -> {
                if (needPasswordInput() && b.etDecPwd.text.isNullOrEmpty()) {
                    toast("请输入统一密码"); false
                } else true
            }
            BatchOp.ENCRYPT -> {
                if (b.etEncOwner.text.isNullOrEmpty()) {
                    toast("权限密码必填"); false
                } else true
            }
        }
    }

    // ---------------------------------------------------------------- 执行

    private fun buildConfig(): BatchConfig = when (op) {
        BatchOp.WATERMARK -> {
            val family = FontProvider.Family.SANS
            BatchConfig.Watermark(
                WatermarkConfig(
                    kind = wmKind,
                    text = b.etWmText.text?.toString().orEmpty(),
                    family = family,
                    weight = 400,
                    sizePct = b.sliderWmSize.value,
                    colorArgb = wmColor,
                    imageFile = wmImageFile,
                    alpha = b.sliderWmAlpha.value / 100f,
                    rotationDeg = b.sliderWmAngle.value,
                    layout = if (b.btnWmSingle.isChecked) WatermarkLayout.SINGLE else WatermarkLayout.TILE,
                    hGapPt = b.sliderWmHGap.value,
                    vGapPt = b.sliderWmVGap.value,
                    hOffsetPt = b.sliderWmOffsetH.value,
                    vOffsetPt = b.sliderWmOffsetV.value,
                    selection = PageSelection.All,
                ).normalized(),
            )
        }

        BatchOp.REMOVE_WATERMARK -> {
            val byText = b.cgRmMode.checkedChipId == R.id.chipRmText
            BatchConfig.RemoveWatermark(
                autoAnnotAndXobj = !byText,
                text = b.etRmText.text?.toString().orEmpty(),
                wholeBlock = b.chipRmWhole.isChecked,
            )
        }

        BatchOp.DECRYPT -> {
            val strategy = when (b.rgPwd.checkedRadioButtonId) {
                R.id.rbAskEach -> PasswordStrategy.ASK_EACH
                R.id.rbSkipLocked -> PasswordStrategy.SKIP_LOCKED
                else -> PasswordStrategy.UNIFIED
            }
            BatchConfig.Decrypt(strategy, b.etDecPwd.text?.toString().orEmpty())
        }

        BatchOp.ENCRYPT -> {
            val allowed = buildSet {
                if (b.cbPrint.isChecked) add(PdfSecurity.Allow.PRINT)
                if (b.cbCopy.isChecked) add(PdfSecurity.Allow.COPY)
                if (b.cbModify.isChecked) add(PdfSecurity.Allow.MODIFY)
                if (b.cbAnnotate.isChecked) add(PdfSecurity.Allow.ANNOTATE)
            }
            BatchConfig.Encrypt(
                openPassword = b.etEncOpen.text?.toString().orEmpty(),
                ownerPassword = b.etEncOwner.text?.toString().orEmpty(),
                keyLength = if (b.chipAes256.isChecked) 256 else 128,
                allowed = allowed,
            )
        }
    }

    private fun runBatch(indices: List<Int>) {
        val out = output ?: return toast("请先选择输出目录")
        if (indices.isEmpty()) return toast("没有待处理的文件")

        val e = currentEstimate()
        val policy = BatchMemoryPolicy(budgetBytes = budgetKind.bytes(e.availableBytes), speed = speed)
        val config = buildConfig()

        b.groupProgress.visibility = View.VISIBLE
        b.btnRetry.visibility = View.GONE
        b.btnOpenDir.visibility = View.GONE
        b.btnStart.isEnabled = false
        b.tvSummary.text = "处理中…"
        running = true
        renderProgress()

        val runner = BatchRunner(
            policy = policy,
            onItem = { index, item ->
                runOnUiThread {
                    renderProgress()
                    b.tvSummary.text = progressText()
                    // 只更新对应行
                    updateProgressRow(index, item)
                }
            },
            availableBytes = { BatchMemoryEstimator.readAvailableBytes(this) },
            onStall = { item, avail -> askStall(item.displayName, avail) },
            process = { item -> processOne(item, config, out, policy) },
        )

        runJob = lifecycleScope.launch {
            val summary = try {
                withContext(Dispatchers.IO) { runner.run(items, indices) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                null
            }

            running = false
            b.btnStart.isEnabled = true
            b.tvSummary.text = if (summary != null) {
                val lockedSkipped = items.count {
                    it.status == BatchStatus.SKIPPED && (it.message?.contains("密码") == true)
                }
                buildString {
                    append("完成：成功 ${summary.success} · 失败 ${summary.failed} · 跳过 ${summary.skipped}")
                    if (lockedSkipped > 0) append("（其中 $lockedSkipped 个因需要密码）")
                    if (summary.cancelled) append("（已取消）")
                }
            } else {
                "已取消"
            }
            b.btnRetry.visibility = if (items.any { it.status == BatchStatus.FAILED || it.status == BatchStatus.SKIPPED }) View.VISIBLE else View.GONE
            b.btnOpenDir.visibility = View.VISIBLE
            b.btnCancel.text = "取消"
            renderProgress()
        }
    }

    private fun cancelBatch() {
        if (!running) {
            b.groupProgress.visibility = View.GONE
            return
        }
        runJob?.cancel()
        toast("正在停止（当前文件处理完后停止）")
    }

    private fun retryFailed() {
        if (running) return
        // 閲嶈瘯銆屽け璐?+ 璺宠繃銆嶏細渚夸簬鎹㈠瘑鐮佺瓥鐣ュ悗閲嶈窇
        items.forEachIndexed { i, item ->
            if (item.status == BatchStatus.FAILED || item.status == BatchStatus.SKIPPED) {
                items[i] = item.copy(status = BatchStatus.PENDING, message = null, elapsedMs = 0)
            }
        }
        val idx = BatchRunner.pendingIndices(items)
        if (idx.isEmpty()) return toast("娌℃湁闇€瑕侀噸璇曠殑鏂囦欢")
        runBatch(idx)
    }

    private fun confirmQuit() {
        AlertDialog.Builder(this)
            .setTitle("停止批量处理？")
            .setMessage("当前文件会在处理完后停止，已完成的文件不会回滚。")
            .setPositiveButton("停止并退出") { _, _ -> runJob?.cancel(); finish() }
            .setNegativeButton("继续处理", null)
            .show()
    }

    // ---------------------------------------------------------------- 单个文件处理

    private suspend fun processOne(
        item: BatchItem,
        config: BatchConfig,
        out: BatchOutput,
        policy: BatchMemoryPolicy,
    ) {
        // 加密文件：按密码策略取密码（跳过策略会抛 SkipException）
        val pwd = resolvePassword(item)

        val src = fileAccess.copyToCache(item.uri)
        val work = File(fileAccess.cacheDir, "batch_${System.currentTimeMillis()}.pdf")
        try {
            val mode = if (policy.slowMode) MemoryMode.LOW_MEMORY else SettingsStore.memoryMode
            val mem = MemoryProfile.pick(
                totalBytes = src.length(),
                scratchDir = fileAccess.scratchDir,
                mode = mode,
                scratchLimit = SettingsStore.scratchLimit,
            )

            when (config) {
                is BatchConfig.Watermark -> {
                    val r = WatermarkEngine.apply(applicationContext, src, work, config.config, mem, pwd)
                    if (!r.ok) error(r.message ?: "加水印失败")
                }

                is BatchConfig.RemoveWatermark -> removeWatermark(src, work, config, mem, pwd)

                is BatchConfig.Decrypt -> {
                    val r = PdfSecurity.decrypt(src, pwd ?: "", work, mem)
                    if (!r.ok) error(r.message ?: "解密失败")
                }

                is BatchConfig.Encrypt -> {
                    // 已加密源 = 换密码：先解密到临时文件，再重新加密
                    var encryptSource = src
                    val decTmp = File(fileAccess.cacheDir, "batch_dec_${System.currentTimeMillis()}.pdf")
                    if (item.locked) {
                        val dr = PdfSecurity.decrypt(src, pwd ?: "", decTmp, mem)
                        if (!dr.ok) error(dr.message ?: "解密失败（换密码需要先能打开原文件）")
                        encryptSource = decTmp
                    }
                    try {
                        val r = PdfSecurity.encrypt(
                            source = encryptSource,
                            output = work,
                            ownerPassword = config.ownerPassword,
                            userPassword = config.openPassword,
                            allowed = config.allowed,
                            keyLength = config.keyLength,
                            memory = mem,
                        )
                        if (!r.ok) error(r.message ?: "加密失败")
                    } finally {
                        runCatching { decTmp.delete() }
                    }
                }
            }

            // 写入输出目录
            val taken = out.existingNames()
            val name = BatchNaming.unique(
                BatchNaming.build(item.displayName, b.etSuffix.text?.toString() ?: ""),
                taken,
            )
            val target = out.createFile(name) ?: error("无法在输出目录创建文件")
            try {
                out.write(target, work)
            } catch (t: Throwable) {
                out.deleteIfExists(target)
                throw t
            }
        } finally {
            runCatching { work.delete() }
        }
    }

    private fun removeWatermark(
        src: File,
        work: File,
        config: BatchConfig.RemoveWatermark,
        mem: com.tom_roush.pdfbox.io.MemoryUsageSetting,
        password: String?,
    ) {
        val plan = if (config.autoAnnotAndXobj) {
            // 自动：删注释型 + 「每页都画」的对象型（水印特征）
            val scan = WatermarkScanner.scan(src, mem, password)
            val annotTypes = scan.annotations.map { it.subtype }.toSet()
            val repeatedXobjs = scan.xobjects.filter {
                it.pageCount >= 2 && it.pageCount >= (scan.pageCount * 0.6).toInt()
            }.map { it.name }.toSet()
            if (annotTypes.isEmpty() && repeatedXobjs.isEmpty()) {
                throw BatchRunner.SkipException("未检测到注释/对象型水印")
            }
            WatermarkRemover.Plan(
                annotationSubtypes = annotTypes,
                xobjectNames = repeatedXobjs,
                pageSelection = PageSelection.All,
            )
        } else {
            if (config.text.isBlank()) error("水印文字为空")
            WatermarkRemover.Plan(
                texts = setOf(config.text),
                wholeTextBlock = config.wholeBlock,
                pageSelection = PageSelection.All,
            )
        }

        val r = WatermarkRemover.apply(src, work, plan, mem, password)
        if (!r.ok) {
            if (config.autoAnnotAndXobj) throw BatchRunner.SkipException(r.message ?: "未找到可删除内容")
            error(r.message ?: "去水印失败")
        }
    }

    // ---------------------------------------------------------------- 进度 UI

    private fun renderProgress() {
        b.boxProgress.removeAllViews()
        items.forEachIndexed { index, item -> b.boxProgress.addView(buildRow(index, item)) }
    }

    private fun buildRow(index: Int, item: BatchItem): TextView = TextView(this).apply {
        text = rowText(item)
        textSize = 12f
        setPadding(0, (5 * resources.displayMetrics.density).toInt(), 0, 0)
        tag = "row_$index"
        setTextColor(
            when (item.status) {
                BatchStatus.FAILED -> 0xFFD32F2F.toInt()
                BatchStatus.SKIPPED -> 0xFF9E9E9E.toInt()
                BatchStatus.SUCCESS -> 0xFF2E7D32.toInt()
                else -> 0xFF333333.toInt()
            },
        )
    }

    private fun rowText(item: BatchItem): String {
        val icon = when (item.status) {
            BatchStatus.PENDING -> "⏸"
            BatchStatus.RUNNING -> "⏳"
            BatchStatus.SUCCESS -> "✅"
            BatchStatus.FAILED -> "❌"
            BatchStatus.SKIPPED -> "⏭"
        }
        val status = when (item.status) {
            BatchStatus.PENDING -> "等待"
            BatchStatus.RUNNING -> "处理中…"
            BatchStatus.SUCCESS -> "成功 ${item.elapsedMs / 1000.0}s"
            BatchStatus.FAILED -> "失败：${item.message ?: "未知错误"}"
            BatchStatus.SKIPPED -> "跳过：${item.message ?: ""}"
        }
        return "$icon ${item.displayName}   $status"
    }

    private fun updateProgressRow(index: Int, item: BatchItem) {
        b.boxProgress.findViewWithTag<TextView>("row_$index")?.let {
            it.text = rowText(item)
            it.setTextColor(
                when (item.status) {
                    BatchStatus.FAILED -> 0xFFD32F2F.toInt()
                    BatchStatus.SKIPPED -> 0xFF9E9E9E.toInt()
                    BatchStatus.SUCCESS -> 0xFF2E7D32.toInt()
                    else -> 0xFF333333.toInt()
                },
            )
        }
    }

    private fun progressText(): String {
        val s = items.count { it.status == BatchStatus.SUCCESS }
        val f = items.count { it.status == BatchStatus.FAILED }
        val k = items.count { it.status == BatchStatus.SKIPPED }
        val done = s + f + k
        return "处理中 $done/${items.size} · 成功 $s · 失败 $f · 跳过 $k"
    }

    // ---------------------------------------------------------------- 弹窗

    /** 内存不足时询问 */
    private suspend fun askStall(name: String, avail: Long): BatchRunner.StallAction =
        suspendCancellableCoroutine { cont ->
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("内存不足")
                    .setMessage(
                        "处理「$name」前检测到可用内存仅 ${BatchMemoryEstimator.describeBytes(avail)}。\n\n" +
                            "建议先关闭其他应用，或选择跳过此文件。",
                    )
                    .setPositiveButton("等待 5 秒重试") { _, _ -> cont.resume(BatchRunner.StallAction.WAIT) }
                    .setNeutralButton("跳过此文件") { _, _ -> cont.resume(BatchRunner.StallAction.SKIP) }
                    .setNegativeButton("取消任务") { _, _ -> cont.resume(BatchRunner.StallAction.CANCEL) }
                    .setCancelable(false)
                    .show()
            }
        }

    /** ASK_EACH 密码输入 */
    private suspend fun askPassword(name: String): String? = suspendCancellableCoroutine { cont ->
        runOnUiThread {
            val d = resources.displayMetrics.density
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), 0)
            }
            val et = EditText(this).apply {
                hint = "打开密码"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText(rememberedPwd ?: "")
            }
            container.addView(et)
            AlertDialog.Builder(this)
                .setTitle("输入密码")
                .setMessage(name)
                .setView(container)
                .setPositiveButton("确定") { _, _ ->
                    val pwd = et.text?.toString().orEmpty()
                    rememberedPwd = pwd
                    cont.resume(pwd)
                }
                .setNegativeButton("跳过") { _, _ -> cont.resume(null) }
                .setCancelable(false)
                .show()
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun buildColorRow() {
        val d = resources.displayMetrics.density
        b.wmColorRow.removeAllViews()
        wmPalette.forEach { color ->
            val v = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams((26 * d).toInt(), (26 * d).toInt()).apply {
                    marginEnd = (6 * d).toInt()
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color)
                    setStroke((if (color == wmColor) 3 else 1) * d.toInt(), 0xFF888888.toInt())
                }
                isClickable = true
                setOnClickListener {
                    wmColor = color
                    buildColorRow()
                    schedulePreview()
                }
            }
            b.wmColorRow.addView(v)
        }
    }

    private fun fmt(v: Float): String =
        if (kotlin.math.abs(v - v.toInt()) < 0.05f) v.toInt().toString()
        else String.format(java.util.Locale.US, "%.1f", v)

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}