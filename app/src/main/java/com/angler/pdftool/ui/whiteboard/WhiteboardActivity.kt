package com.angler.pdftool.ui.whiteboard

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.style.AbsoluteSizeSpan
import android.text.Editable
import android.text.style.ForegroundColorSpan
import android.text.InputType
import android.text.Layout
import android.text.Spannable
import android.text.SpannableString
import android.text.TextWatcher
import android.text.style.AlignmentSpan
import android.text.style.LineHeightSpan
import android.text.style.LeadingMarginSpan
import android.text.style.TypefaceSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.angler.pdftool.R
import com.angler.pdftool.core.font.FontProvider
import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.core.pdf.MemoryProfile
import com.angler.pdftool.core.pdf.PdfPageRenderer
import com.angler.pdftool.core.settings.SettingsStore
import com.angler.pdftool.core.whiteboard.ImageItem
import com.angler.pdftool.core.whiteboard.PageKind
import com.angler.pdftool.core.whiteboard.PageSizes
import com.angler.pdftool.core.whiteboard.ParaStyle
import com.angler.pdftool.core.whiteboard.RunStyle
import com.angler.pdftool.core.whiteboard.StyleRun
import com.angler.pdftool.core.whiteboard.TextAlign
import com.angler.pdftool.core.whiteboard.TextBox
import com.angler.pdftool.core.whiteboard.TextRuns
import com.angler.pdftool.core.whiteboard.WbPage
import com.angler.pdftool.core.whiteboard.WbInsertPlan
import com.angler.pdftool.core.whiteboard.WbPageOps
import com.angler.pdftool.core.whiteboard.WhiteboardDocument
import com.angler.pdftool.core.whiteboard.WhiteboardExporter
import com.angler.pdftool.databinding.ActivityWhiteboardBinding
import com.angler.pdftool.databinding.DialogLayoutBinding
import com.angler.pdftool.ui.ink.HsvPickerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 白板编辑器。
 *
 * - 文字框 = 真 EditText 浮层，**支持富文本**：选中部分文字只改那部分样式
 * - 斜体是整框级（Canvas.skew 实现，中英文都生效）
 * - 图片 = 贴图式交互；二指缩放由 [WhiteboardCanvasArea] 拦截
 */
class WhiteboardActivity : AppCompatActivity() {

    private lateinit var b: ActivityWhiteboardBinding
    private lateinit var fileAccess: FileAccess

    private var document: WhiteboardDocument = WhiteboardDocument.createBlank(595.28f, 841.89f)
    private val currentPage: WbPage get() = document.pages[document.currentIndex]

    private val boxViews = LinkedHashMap<String, SkewEditText>()

    /** 模式 B：原 PDF 逐页渲染器（原页背景） */
    private var pageRenderer: PdfPageRenderer? = null
    private var bgJob: Job? = null
    private var bgBitmap: android.graphics.Bitmap? = null

    private var selectedId: String? = null

    /** 正在编辑（可打字）的文字框 id；null 表示不在编辑 */
    private var editingTextId: String? = null

    // ---------- 撤销 / 恢复 ----------
    private val undoStack = ArrayDeque<WhiteboardDocument>()
    private val redoStack = ArrayDeque<WhiteboardDocument>()
    /** 连续输入合并：相同 key 且间隔 <1.2s 只记一次 */
    private var lastHistoryKey: String? = null
    private var lastHistoryAt = 0L
    private var lastEditHintAt = 0L

    companion object {
        const val MAX_HISTORY = 50
        const val MENU_PAGE_SIZE = 1001
        const val MENU_EXPORT = 1002

        // 模式 B（插入到已有 PDF）
        const val EXTRA_SOURCE_PATH = "wb_source_path"
        const val EXTRA_SOURCE_URI = "wb_source_uri"
        const val EXTRA_INSERT_AFTER = "wb_insert_after"
        const val EXTRA_BLANK_COUNT = "wb_blank_count"
        const val EXTRA_BLANK_W = "wb_blank_w"
        const val EXTRA_BLANK_H = "wb_blank_h"
        const val EXTRA_PAGE_SIZES = "wb_page_sizes"
    }

    /** 程序修改文本/span 时抑制 TextWatcher */
    private var suppressWatcher = false

    /** 程序设置焦点/光标时抑制 onSelectionChanged（否则会误清「输入样式」） */
    private var suppressCaret = false

    private val palette = intArrayOf(
        0xFF000000.toInt(), 0xFF434343.toInt(), 0xFF666666.toInt(), 0xFF999999.toInt(), 0xFFB7B7B7.toInt(),
        0xFFFFFFFF.toInt(), 0xFFE53935.toInt(), 0xFFFB8C00.toInt(), 0xFFFDD835.toInt(), 0xFF43A047.toInt(),
        0xFF00ACC1.toInt(), 0xFF1E88E5.toInt(), 0xFF3949AB.toInt(), 0xFF8E24AA.toInt(), 0xFFD81B60.toInt(),
    )
    private var currentColor = palette[0]
    /** 用户最近一次用色盘选的自定义色 */
    private var customColor: Int? = null

    private val commonSizes = listOf(8, 9, 10, 11, 12, 14, 16, 18, 20, 22, 24, 28, 32, 36, 40, 48, 56, 64, 72)


    private val pickImage = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) addImage(uri) }

    private val createDoc = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri -> if (uri != null) doExport(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityWhiteboardBinding.inflate(layoutInflater)
        setContentView(b.root)
        supportActionBar?.title = "白板"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        fileAccess = FileAccess(this)
        initFromIntent()

        setupTools()
        setupStylePanel()
        setupImagePanel()
        setupPageBar()
        setupActions()

        b.canvasArea.onCanvasTouch = { e -> b.canvas.handleTouch(e) }
        b.canvas.onBlankTap = { xPt, yPt -> onBlankTap(xPt, yPt) }
        b.canvas.onTextLongPress = { id -> startEditing(id) }
        b.canvas.onPageEdited = { updated -> applyEditedPage(updated) }
        b.canvas.onViewportChanged = { syncTextViews(full = false) }
        b.canvas.onSelectionChanged = { imageId, textId -> onSelectionChanged(imageId, textId) }

        installCanvasHeightFence()
        render()
    }

    /** 模式 B：从 Intent 参数构建「原 PDF + 插入白板页」的文档 */
    private fun initFromIntent() {
        val path = intent.getStringExtra(EXTRA_SOURCE_PATH) ?: return
        val file = File(path)
        if (!file.exists()) {
            toast("原 PDF 已不存在")
            return
        }
        val flat = intent.getFloatArrayExtra(EXTRA_PAGE_SIZES) ?: FloatArray(0)
        val sizes = (0 until flat.size / 2).map {
            WbInsertPlan.PageSizePtChoice(flat[it * 2], flat[it * 2 + 1])
        }
        val cfg = WbInsertPlan.Config(
            insertAfterPage = intent.getIntExtra(EXTRA_INSERT_AFTER, sizes.size),
            blankCount = intent.getIntExtra(EXTRA_BLANK_COUNT, 1),
            blankWidthPt = intent.getFloatExtra(EXTRA_BLANK_W, 595.28f),
            blankHeightPt = intent.getFloatExtra(EXTRA_BLANK_H, 841.89f),
        )
        document = WbInsertPlan.build(
            sourceFile = file,
            sourceUri = intent.getStringExtra(EXTRA_SOURCE_URI) ?: "",
            pageSizes = sizes,
            config = cfg,
        )
        pageRenderer = PdfPageRenderer(file)
        supportActionBar?.title = "白板（插入 ${cfg.blankCount} 页）"
    }

    /** 当前页是否只读（原 PDF 页） */
    private fun isReadOnlyPage(): Boolean = currentPage.kind != PageKind.BLANK

    /** 原 PDF 页：异步渲染背景图 */
    private fun updatePageBackground() {
        bgJob?.cancel()
        val page = currentPage
        val r = pageRenderer
        if (page.kind != PageKind.ORIGINAL || r == null) {
            b.canvas.setPageBackground(null)
            return
        }
        val expectIndex = page.sourcePageIndex
        bgJob = lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) { r.render(expectIndex, 1600, 1600) }
            if (isFinishing || isDestroyed) return@launch
            val now = currentPage
            if (now.kind != PageKind.ORIGINAL || now.sourcePageIndex != expectIndex) {
                bmp?.recycle()
                return@launch
            }
            val old = bgBitmap
            bgBitmap = bmp
            b.canvas.setPageBackground(bmp)
            if (old !== bmp) runCatching { old?.recycle() }
        }
    }
    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, MENU_PAGE_SIZE, 0, "页面尺寸")
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        menu.add(0, MENU_EXPORT, 1, "导出")
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        MENU_PAGE_SIZE -> { showPageSizeDialog(); true }
        MENU_EXPORT -> { startExport(); true }
        else -> super.onOptionsItemSelected(item)
    }

    // ================================================================ 多页

    private fun setupPageBar() {
        b.pageBar.btnPrevPage.setOnClickListener { switchPage(-1) }
        b.pageBar.btnNextPage.setOnClickListener { switchPage(1) }
        b.pageBar.btnAddPage.setOnClickListener { addPage() }
        b.pageBar.btnPageMenu.setOnClickListener { showPageMenu() }
    }

    /** 点页码切页 */
    private fun switchToPage(index: Int) {
        val updated = WbPageOps.gotoPage(document, index) ?: return
        stopEditing()
        selectedId = null
        b.canvas.clearSelection()
        document = updated
        render()
    }

    private fun switchPage(delta: Int) = switchToPage(document.currentIndex + delta)

    private fun addPage() {
        val next = WbPageOps.addPage(document)
        if (next == null) {
            toast("最多 ${WhiteboardDocument.MAX_PAGES} 页")
            return
        }
        pushHistory()
        document = next
        stopEditing()
        selectedId = null
        b.canvas.clearSelection()
        render()
        toast("已添加第 ${document.currentIndex + 1} 页")
    }

    private fun duplicatePage() {
        val next = WbPageOps.duplicatePage(document)
        if (next == null) {
            toast("最多 ${WhiteboardDocument.MAX_PAGES} 页")
            return
        }
        pushHistory()
        document = next
        stopEditing()
        selectedId = null
        b.canvas.clearSelection()
        render()
        toast("已复制到第 ${document.currentIndex + 1} 页")
    }

    private fun deletePage() {
        if (document.pageCount <= 1) {
            toast("至少要保留一页")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("删除第 ${document.currentIndex + 1} 页？")
            .setMessage("这一页上的内容会一起删除，可用「撤销」恢复。")
            .setPositiveButton("删除") { _, _ ->
                val next = WbPageOps.deletePage(document) ?: return@setPositiveButton
                pushHistory()
                document = next
                stopEditing()
                selectedId = null
                b.canvas.clearSelection()
                render()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun movePage(delta: Int) {
        val next = WbPageOps.movePage(document, delta)
        if (next == null) {
            toast(if (delta < 0) "已经是第一页" else "已经是最后一页")
            return
        }
        pushHistory()
        document = next
        render()
    }

    /** 页管理菜单 */
    private fun showPageMenu() {
        if (isReadOnlyPage()) { toast("原 PDF 页只读，不能做页管理"); return }
        val items = arrayOf(
            "复制当前页",
            "删除当前页",
            "当前页左移",
            "当前页右移",
            "本页页面尺寸…",
        )
        AlertDialog.Builder(this)
            .setTitle("页管理（共 ${document.pageCount} 页）")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> duplicatePage()
                    1 -> deletePage()
                    2 -> movePage(-1)
                    3 -> movePage(1)
                    4 -> showPageSizeDialog()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 重建页码列表（页码 chip + 当前页高亮） */
    private fun refreshPageBar() {
        val d = resources.displayMetrics.density
        b.pageBar.pageList.removeAllViews()
        val total = document.pageCount
        val chipSize = (30 * d).toInt()

        var blankOrdinal = 0
        for (i in 0 until total) {
            val current = i == document.currentIndex
            val page = document.pages[i]
            val isOriginal = page.kind == PageKind.ORIGINAL
            val label = if (isOriginal) {
                "原${page.sourcePageIndex + 1}"
            } else {
                blankOrdinal++
                blankOrdinal.toString()
            }

            val bgColor = when {
                isOriginal && current -> 0xFF8D939B.toInt()
                isOriginal -> 0xFFE8EAED.toInt()
                current -> 0xFF1E88E5.toInt()
                else -> 0xFFE3E7EC.toInt()
            }
            val textColor = when {
                current -> 0xFFFFFFFF.toInt()
                isOriginal -> 0xFF6B7178.toInt()
                else -> 0xFF333333.toInt()
            }

            val chip = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10f)
                setTextColor(textColor)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, chipSize,
                ).apply {
                    marginStart = (2 * d).toInt()
                    marginEnd = (2 * d).toInt()
                }
                minWidth = chipSize
                setPadding((5 * d).toInt(), 0, (5 * d).toInt(), 0)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 6f * d
                    setColor(bgColor)
                    setStroke(
                        (1 * d).toInt(),
                        if (current) bgColor else 0xFFC9CFD6.toInt(),
                    )
                }
                contentDescription = if (isOriginal) {
                    "原 PDF 第 ${page.sourcePageIndex + 1} 页（只读）"
                } else {
                    "白板第 $blankOrdinal 页"
                }
                isClickable = true
            }
            chip.setOnClickListener { switchToPage(i) }
            b.pageBar.pageList.addView(chip)
        }

        b.pageBar.tvPageIndicator.text = WbPageOps.indicator(document)
        b.pageBar.btnPrevPage.isEnabled = document.currentIndex > 0
        b.pageBar.btnPrevPage.alpha = if (b.pageBar.btnPrevPage.isEnabled) 1f else 0.35f
        b.pageBar.btnNextPage.isEnabled = document.currentIndex < total - 1
        b.pageBar.btnNextPage.alpha = if (b.pageBar.btnNextPage.isEnabled) 1f else 0.35f
        b.pageBar.btnAddPage.isEnabled = total < WhiteboardDocument.MAX_PAGES
        b.pageBar.btnAddPage.alpha = if (b.pageBar.btnAddPage.isEnabled) 1f else 0.35f

        // 让当前页 chip 可见
        b.pageBar.pageList.post {
            val child = b.pageBar.pageList.getChildAt(document.currentIndex) ?: return@post
            b.pageBar.pageScroll.smoothScrollTo(
                (child.left - b.pageBar.pageScroll.width / 2 + child.width / 2).coerceAtLeast(0),
                0,
            )
        }
    }
    // ================================================================ 撤销 / 恢复

    /** 记录一次可撤销变更；key 相同且间隔很短时合并（连续打字只记一条） */
    private fun pushHistory(key: String? = null) {
        val now = SystemClock.uptimeMillis()
        if (key != null && key == lastHistoryKey && now - lastHistoryAt < 1200) {
            lastHistoryAt = now
            return
        }
        undoStack.addLast(document)
        while (undoStack.size > MAX_HISTORY) undoStack.removeFirst()
        redoStack.clear()
        lastHistoryKey = key
        lastHistoryAt = now
        refreshUndoRedo()
    }

    private fun undo() {
        val prev = undoStack.removeLastOrNull() ?: return
        redoStack.addLast(document)
        applyHistory(prev)
    }

    private fun redo() {
        val next = redoStack.removeLastOrNull() ?: return
        undoStack.addLast(document)
        applyHistory(next)
    }

    private fun applyHistory(doc: WhiteboardDocument) {
        document = doc
        lastHistoryKey = null
        stopEditing()
        selectedId = null
        b.canvas.clearSelection()
        render()
        refreshUndoRedo()
    }

    private fun refreshUndoRedo() {
        val cu = undoStack.isNotEmpty()
        val cr = redoStack.isNotEmpty()
        b.btnUndo.isEnabled = cu
        b.btnUndo.alpha = if (cu) 1f else 0.4f
        b.btnRedo.isEnabled = cr
        b.btnRedo.alpha = if (cr) 1f else 0.4f
    }

    // ================================================================ 渲染

    private fun render() {
        b.canvas.setPage(currentPage)
        updatePageBackground()
        syncTextViews(full = true)
        updatePanels()
        refreshPageBar()
        applyReadOnlyState()
    }

    /** 原 PDF 页只读：禁用新建/插入按钮 */
    private fun applyReadOnlyState() {
        val ro = isReadOnlyPage()
        listOf(b.btnNewText, b.btnInsertImage).forEach {
            it.isEnabled = !ro
            it.alpha = if (ro) 0.4f else 1f
        }
    }

    private fun updateCurrentPage(updated: WbPage) {
        pushHistory()
        document = document.copy(
            pages = document.pages.mapIndexed { i, p ->
                if (i == document.currentIndex) updated else p
            },
        )
        b.canvas.updatePageInPlace(currentPage)
        syncTextViews(full = true)
    }

    private fun applyEditedPage(updated: WbPage) {
        pushHistory()
        document = document.copy(
            pages = document.pages.mapIndexed { i, p ->
                if (i == document.currentIndex) updated else p
            },
        )
        syncTextViews(full = false)
    }

    // ---------------------------------------------------------------- 键盘与画布

    private var maxRootHeight = 0

    /**
     * 冻结画布高度：键盘弹出时窗口变矮，但画布尺寸/位置/缩放必须保持不变。
     * 只在窗口高度达到历史最大值（键盘收起）时更新基准。
     */
    private fun installCanvasHeightFence() {
        b.root.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val h = bottom - top
            if (h <= 0) return@addOnLayoutChangeListener
            if (h < maxRootHeight) return@addOnLayoutChangeListener
            maxRootHeight = h

            val toolbarH = b.toolbarBar.height
            if (toolbarH <= 0) return@addOnLayoutChangeListener
            val target = h - toolbarH
            if (target <= 0) return@addOnLayoutChangeListener

            val lp = b.canvasArea.layoutParams as? android.widget.LinearLayout.LayoutParams
                ?: return@addOnLayoutChangeListener
            if (lp.height != target || lp.weight != 0f) {
                lp.height = target
                lp.weight = 0f
                b.canvasArea.layoutParams = lp
            }
        }
    }

    // ---------------------------------------------------------------- 文字框浮层

    private fun syncTextViews(full: Boolean) {
        val page = currentPage
        val scale = b.canvas.viewScale()

        if (full) {
            val ids = page.texts.map { it.id }.toSet()
            boxViews.keys.filter { it !in ids }.forEach { id ->
                boxViews.remove(id)?.let { b.canvasArea.removeView(it) }
            }
        }

        for (box in page.texts) {
            val et = boxViews.getOrPut(box.id) { createBoxView(box) }
            applyBoxLayout(et, box, scale)
            if (full) applyBoxSkew(et, box)

            val cur = et.text?.toString() ?: ""
            if (cur == box.text) {
                // 文字没变：就地刷新样式区间（保留光标与选区）
                val ed = et.text
                if (ed is Spannable) {
                    suppressWatcher = true
                    try {
                        applySpans(ed, box, scale)
                    } finally {
                        suppressWatcher = false
                    }
                }
            } else {
                val selS = et.selectionStart.coerceIn(0, box.text.length)
                val selE = et.selectionEnd.coerceIn(0, box.text.length)
                suppressWatcher = true
                try {
                    et.setText(buildSpannable(box, scale), TextView.BufferType.SPANNABLE)
                    et.setSelection(selS.coerceAtMost(box.text.length), selE.coerceAtMost(box.text.length))
                } finally {
                    suppressWatcher = false
                }
            }
        }
        updateTextBoxInteractivity()
    }

    private fun createBoxView(box: TextBox): SkewEditText {
        val et = SkewEditText(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(2, 2, 2, 2)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            isSingleLine = false
            gravity = Gravity.TOP or Gravity.START
            // 关掉字体额外留白：否则大字号 Span 会把首行整体往下推、行高与光标也会被撑大
        includeFontPadding = false
        setLineSpacing(0f, 1f)
            isFocusableInTouchMode = false
        }
        et.setOnClickListener { selectBox(box.id) }
        et.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) selectBox(box.id) }
        // 光标移动 → 丢弃「输入样式」，工具栏改为回显光标处的真实格式
        et.onCaretChanged = caretHandler@{ _, _ ->
            if (suppressWatcher || suppressCaret) return@caretHandler
            val cur = currentPage.texts.firstOrNull { it.id == box.id } ?: return@caretHandler
            if (cur.pendingStyle != null || cur.pendingPara != null) {
                // 光标移动 → 丢弃「输入样式」，改为回显光标处真实格式
                val cleared = cur.copy(pendingStyle = null, pendingPara = null)
                document = document.copy(
                    pages = document.pages.mapIndexed { i, pg ->
                        if (i == document.currentIndex) {
                            pg.copy(texts = pg.texts.map { if (it.id == box.id) cleared else it })
                        } else pg
                    },
                )
                b.canvas.updatePageInPlace(currentPage)
                syncStyleControls(cleared)
            } else {
                syncStyleControls(cur)
            }
        }

        et.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, bb: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, bb: Int, c: Int) {}

            override fun afterTextChanged(s: Editable?) {
                if (suppressWatcher) return
                val text = s?.toString() ?: return
                val p = currentPage
                val target = p.texts.firstOrNull { it.id == box.id } ?: return
                if (target.text == text) return

                // 富文本：按编辑位置调整样式区间
                val newRuns = TextRuns.adjustAfterEdit(target.text, target.runs, text, target.pendingStyle)
                val newParas = adjustParaStyles(target, text, s?.length ?: 0)
                val updated = target.copy(text = text, runs = newRuns, paraStyles = newParas)
                pushHistory("text:${box.id}")
                document = document.copy(
                    pages = document.pages.mapIndexed { i, pg ->
                        if (i == document.currentIndex) {
                            pg.copy(texts = pg.texts.map { if (it.id == box.id) updated else it })
                        } else pg
                    },
                )
                b.canvas.updatePageInPlace(currentPage)

                // 就地刷新 span，保留输入法状态
                if (s is Spannable) {
                    suppressWatcher = true
                    try {
                        applySpans(s, updated, b.canvas.viewScale())
                    } finally {
                        suppressWatcher = false
                    }
                }
            }
        })
        b.canvasArea.addView(et)
        return et
    }

    /** 换行导致段落数变化时，同步调整段落样式列表 */
    private fun adjustParaStyles(old: TextBox, newText: String, caret: Int): List<ParaStyle> {
        val oldCount = old.paragraphCount()
        val newCount = newText.count { it == '\n' } + 1
        val list = old.normalizedParaStyles().toMutableList()
        if (newCount == oldCount) return list

        val at = newText.take(caret.coerceIn(0, newText.length))
            .count { it == '\n' }
            .coerceIn(0, (list.size - 1).coerceAtLeast(0))

        if (newCount > oldCount) {
            val style = old.pendingPara ?: list.getOrNull(at) ?: old.defaultPara()
            repeat(newCount - oldCount) {
                list.add((at + 1).coerceAtMost(list.size), style)
            }
        } else {
            repeat(oldCount - newCount) {
                if (list.size > 1) list.removeAt(at.coerceIn(0, list.size - 1))
            }
        }
        return list
    }
    private fun buildSpannable(box: TextBox, scale: Float): SpannableString {
        val sp = SpannableString(box.text)
        applySpans(sp, box, scale)
        return sp
    }

    /** 把富文本样式写成 Android Span（Typeface / 字号 / 颜色） */
    private fun applySpans(target: Spannable, box: TextBox, scale: Float) {
        // 先清掉我们自己加的 span（保留输入法的 composing span）
        target.getSpans(0, target.length, TypefaceSpan::class.java).forEach { target.removeSpan(it) }
        target.getSpans(0, target.length, AbsoluteSizeSpan::class.java).forEach { target.removeSpan(it) }
        target.getSpans(0, target.length, ForegroundColorSpan::class.java).forEach { target.removeSpan(it) }
        target.getSpans(0, target.length, LeadingMarginSpan::class.java).forEach { target.removeSpan(it) }
        target.getSpans(0, target.length, AlignmentSpan::class.java).forEach { target.removeSpan(it) }
        target.getSpans(0, target.length, LineHeightSpan::class.java).forEach { target.removeSpan(it) }

        for (r in box.normalizedRuns()) {
            if (r.end <= r.start) continue
            val end = r.end.coerceAtMost(target.length)
            val start = r.start.coerceIn(0, end)
            if (end <= start) continue
            val tf = FontProvider.typefaceFor(this, r.style.family, r.style.weight)
            target.setSpan(TypefaceSpan(tf), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            val px = (r.style.sizePt * scale).toInt().coerceAtLeast(1)
            target.setSpan(AbsoluteSizeSpan(px), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            target.setSpan(
                ForegroundColorSpan(r.style.colorArgb), start, end,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }

        // 段落样式：对齐 / 行距 / 首行缩进（逐段，支持选中部分段落单独设置）
        WbParaSpans.apply(
            target = target,
            text = box.text,
            styleOf = { i -> box.paraStyleOf(i) },
            sizeAt = { i -> box.styleAt(i).sizePt },
            scale = scale,
            // 各段行距一致时已由 EditText.setLineSpacing 处理，避免叠加导致行高/光标异常
            skipLineSpacing = box.uniformPara() != null,
        )
    }
    private fun applyBoxLayout(et: EditText, box: TextBox, scale: Float) {
        val lp = et.layoutParams as? FrameLayout.LayoutParams ?: FrameLayout.LayoutParams(0, 0).also {
            et.layoutParams = it
        }
        lp.width = (box.wPt * scale).toInt().coerceAtLeast(1)
        lp.height = (box.hPt * scale).toInt().coerceAtLeast(1)
        lp.leftMargin = b.canvas.ptToViewX(box.xPt).toInt()
        lp.topMargin = b.canvas.ptToViewY(box.yPt).toInt()
        et.layoutParams = lp
    }

    /** 整框斜体 + 对齐 + 行距（字符样式由 Span 负责） */
    private fun applyBoxSkew(et: SkewEditText, box: TextBox) {
        // 与 PDF 导出的 shear 0.21 对齐
        et.skewX = if (box.italic) -0.21f else 0f
        et.gravity = when (box.align) {
            TextAlign.LEFT -> Gravity.TOP or Gravity.START
            TextAlign.CENTER -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
            TextAlign.RIGHT -> Gravity.TOP or Gravity.END
        }
        // Android 的行高 ≈ 字号 × 1.17；用系统 setLineSpacing 而不是自定义 LineHeightSpan，
        // 否则第一行会被推下去、光标也会被撑高。
        val uniform = box.uniformPara()
        val mult = ((uniform?.lineSpacing ?: box.paraStyleOf(0).lineSpacing) / 1.17f)
            .coerceIn(0.7f, 3f)
        et.setLineSpacing(0f, mult)
        et.invalidate()
    }

    private fun updateTextBoxInteractivity() {
        boxViews.forEach { (id, et) ->
            val editing = id == editingTextId
            et.isFocusableInTouchMode = editing
            et.isFocusable = editing
            et.isClickable = editing
            et.isLongClickable = editing
            et.isEnabled = editing
        }
    }

    // ================================================================ 工具

    private fun setupTools() {
        // 「选择」是唯一状态：点它 = 取消选择 / 退出编辑
        b.chipSelect.setOnClickListener {
            selectedId = null
            stopEditing()
            b.canvas.clearSelection()
            updatePanels()
        }
        // 「新建文本框」：动作按钮，点一次建一个，不做选中态
        b.btnNewText.setOnClickListener { createDefaultTextBox() }
        // 「插入图片」：动作按钮，点一次弹一次选择器
        b.btnInsertImage.setOnClickListener { pickImage.launch(arrayOf("image/*")) }
    }

    /** 点击空白：取消选择并退出编辑（新建文字框只能靠顶部按钮） */
    private fun onBlankTap(xPt: Float, yPt: Float) {
        selectedId = null
        stopEditing()
        b.canvas.clearSelection()
        updatePanels()
    }

    /** 进入编辑态：只有正在编辑的文字框可打字，其余交给画布处理点击/拖动 */
    private fun startEditing(id: String) {
        editingTextId = id
        updateTextBoxInteractivity()
        selectedId = id
        b.canvas.selectText(id)
        updatePanels()
        val box = currentPage.texts.firstOrNull { it.id == id } ?: return
        syncStyleControls(box)
        boxViews[id]?.let { et ->
            et.post {
                et.requestFocus()
                et.setSelection(et.text?.length ?: 0)
                showKeyboard(et)
            }
        }
    }

    private fun stopEditing() {
        editingTextId = null
        currentFocus?.clearFocus()
        hideKeyboard()
        updateTextBoxInteractivity()
    }

    /**
     * 推荐文字框：上下留 12%、左右留 11% 的页边距，
     * 点「文字」工具时直接生成，用户不用再画框。
     */
    private fun createDefaultTextBox() {
        if (isReadOnlyPage()) { toast("原 PDF 页只读，请切到白板页"); return }
        val page = currentPage
        val box = TextBox(
            xPt = page.widthPt * 0.11f,
            yPt = page.heightPt * 0.12f,
            wPt = page.widthPt * 0.78f,
            hPt = page.heightPt * 0.76f,
            runs = listOf(StyleRun(0, 0, RunStyle(colorArgb = currentColor))),
        )
        updateCurrentPage(page.copy(texts = page.texts + box))
        // 新建后直接进入编辑，用户可立即打字
        startEditing(box.id)
    }

    /** 对话框关闭后把焦点还给文字框，否则继续打字会没反应 */
    private fun refocusTextBox(caretEnd: Boolean = true) {
        if (editingTextId == null) return
        val id = selectedId ?: return
        val et = boxViews[id] ?: return
        // 注意：这里会触发 onSelectionChanged，必须抑制，
        // 否则刚在对话框里设好的「输入样式」会被当成「光标移动」清掉
        suppressCaret = true
        et.isFocusableInTouchMode = true
        et.requestFocus()
        val len = et.text?.length ?: 0
        val pos = if (caretEnd) len else et.selectionStart.coerceIn(0, len)
        et.setSelection(pos)
        showKeyboard(et)
        et.post { suppressCaret = false }
    }
    private fun selectBox(id: String) {
        if (selectedId == id && b.canvas.selectedImageId == null) return
        selectedId = id
        b.canvas.selectText(id)
        updatePanels()
        currentPage.texts.firstOrNull { it.id == id }?.let { syncStyleControls(it) }
    }

    private fun onSelectionChanged(imageId: String?, textId: String?) {
        selectedId = textId
        // 选到别的对象时，退出原来那个文字框的编辑态
        if (textId != editingTextId) stopEditing()
        if (textId != null) {
            currentPage.texts.firstOrNull { it.id == textId }?.let { syncStyleControls(it) }
            maybeShowEditHint()
        }
        updatePanels()
    }

    /** 选中文本框时短暂提示如何进入编辑（3 秒内不重复弹） */
    private fun maybeShowEditHint() {
        val now = SystemClock.uptimeMillis()
        if (now - lastEditHintAt < 3000) return
        lastEditHintAt = now
        Toast.makeText(this, "长按文本框进入文字编辑", Toast.LENGTH_SHORT).show()
    }
    private fun updatePanels() {
        val hasText = selectedId != null
        val hasImage = b.canvas.selectedImageId != null
        b.stylePanel.visibility = if (hasText) View.VISIBLE else View.GONE
        b.imagePanel.visibility = if (hasImage) View.VISIBLE else View.GONE
    }

    // ================================================================ 图片面板

    private fun setupImagePanel() {
        b.btnRotate90.setOnClickListener {
            val id = b.canvas.selectedImageId ?: return@setOnClickListener
            val p = currentPage
            val img = p.images.firstOrNull { it.id == id } ?: return@setOnClickListener
            val updated = img.copy(rotationDeg = ((img.rotationDeg + 90f) % 360f + 360f) % 360f)
            updateCurrentPage(p.copy(images = p.images.map { if (it.id == id) updated else it }))
            b.canvas.selectImage(updated)
        }
        b.btnDeleteImage.setOnClickListener {
            val id = b.canvas.selectedImageId ?: return@setOnClickListener
            updateCurrentPage(currentPage.copy(images = currentPage.images.filterNot { it.id == id }))
            b.canvas.clearSelection()
            updatePanels()
        }
    }

    // ================================================================ 样式面板（富文本）

    private fun setupStylePanel() {
        listOf(b.btnBold, b.btnItalic).forEach { it.isCheckable = true }

        b.btnFont.setOnClickListener { showFontDialog() }
        b.btnSize.setOnClickListener { showSizeDialog() }
        b.btnColor.setOnClickListener { showColorDialog() }

        b.btnBold.setOnClickListener {
            // 切换：选中区第一个字符是粗体 → 取消，否则加粗
            val cur = currentStyle()
            val target = if (cur.weight >= 700) 400 else 700
            applyStyleToTarget { it.copy(weight = target) }
        }
        b.btnItalic.setOnClickListener {
            val id = selectedId ?: return@setOnClickListener
            val box = currentPage.texts.firstOrNull { it.id == id } ?: return@setOnClickListener
            val updated = box.copy(italic = !box.italic)
            updateCurrentPage(
                currentPage.copy(texts = currentPage.texts.map { if (it.id == id) updated else it })
            )
            b.btnItalic.isChecked = updated.italic
        }
        b.btnLayout.setOnClickListener { showLayoutDialog() }

        // 点「编辑」才进入打字状态（单击只做选择/轮换，避免误触）
        b.btnEditBox.setOnClickListener {
            val id = selectedId ?: return@setOnClickListener
            startEditing(id)
        }
        b.btnDeleteBox.setOnClickListener {
            val id = selectedId ?: return@setOnClickListener
            val p = currentPage
            updateCurrentPage(p.copy(texts = p.texts.filterNot { it.id == id }))
            selectedId = null
            b.canvas.clearSelection()
            updatePanels()
        }
    }

    /** 排版（对齐 / 行距 / 首行缩进 / 段间距），参考 Word 段落格式 */
    private fun showLayoutDialog() {
        val id = selectedId ?: return
        val box = currentPage.texts.firstOrNull { it.id == id } ?: return
        val dlg = DialogLayoutBinding.inflate(layoutInflater)

        // ---- 回显（取光标/选区所在段落的样式）----
        val curPs = currentParaStyle()
        dlg.cgAlign.check(
            when (curPs.align) {
                TextAlign.CENTER -> R.id.chipCenter
                TextAlign.RIGHT -> R.id.chipRight
                else -> R.id.chipLeft
            }
        )
        dlg.cgLineSpacing.check(
            when {
                kotlin.math.abs(curPs.lineSpacing - 1.0f) < 0.01f -> R.id.chipLs10
                kotlin.math.abs(curPs.lineSpacing - 1.15f) < 0.01f -> R.id.chipLs115
                kotlin.math.abs(curPs.lineSpacing - 1.25f) < 0.01f -> R.id.chipLs125
                kotlin.math.abs(curPs.lineSpacing - 1.5f) < 0.01f -> R.id.chipLs15
                kotlin.math.abs(curPs.lineSpacing - 2.0f) < 0.01f -> R.id.chipLs20
                else -> R.id.chipLsCustom
            }
        )
        dlg.cgIndent.check(
            when {
                curPs.firstLineIndentChars < 0.01f -> R.id.chipIndent0
                kotlin.math.abs(curPs.firstLineIndentChars - 1f) < 0.01f -> R.id.chipIndent1
                kotlin.math.abs(curPs.firstLineIndentChars - 2f) < 0.01f -> R.id.chipIndent2
                else -> R.id.chipIndentCustom
            }
        )
        dlg.etSpaceBefore.setText(curPs.spaceBeforePt.toInt().toString())
        dlg.etSpaceAfter.setText(curPs.spaceAfterPt.toInt().toString())

        var lineSpacing = curPs.lineSpacing
        var indent = curPs.firstLineIndentChars

        dlg.cgLineSpacing.setOnCheckedStateChangeListener { _, ids ->
            when (ids.firstOrNull()) {
                R.id.chipLs10 -> lineSpacing = 1.0f
                R.id.chipLs115 -> lineSpacing = 1.15f
                R.id.chipLs125 -> lineSpacing = 1.25f
                R.id.chipLs15 -> lineSpacing = 1.5f
                R.id.chipLs20 -> lineSpacing = 2.0f
                R.id.chipLsCustom -> askNumber("自定义行距", "0.8 – 3.0", lineSpacing) { v ->
                    if (v != null) lineSpacing = v.coerceIn(0.8f, 3.0f)
                }
            }
        }
        dlg.cgIndent.setOnCheckedStateChangeListener { _, ids ->
            when (ids.firstOrNull()) {
                R.id.chipIndent0 -> indent = 0f
                R.id.chipIndent1 -> indent = 1f
                R.id.chipIndent2 -> indent = 2f
                R.id.chipIndentCustom -> askNumber("自定义首行缩进（字符）", "0 – 8", indent) { v ->
                    if (v != null) indent = v.coerceIn(0f, 8f)
                }
            }
        }

        AlertDialog.Builder(this)
            .setTitle("排版")
            .setView(dlg.root)
            .setPositiveButton("应用") { _, _ ->
                val align = when (dlg.cgAlign.checkedChipId) {
                    R.id.chipCenter -> TextAlign.CENTER
                    R.id.chipRight -> TextAlign.RIGHT
                    else -> TextAlign.LEFT
                }
                val before = dlg.etSpaceBefore.text?.toString()?.toFloatOrNull()?.coerceIn(0f, 200f) ?: 0f
                val after = dlg.etSpaceAfter.text?.toString()?.toFloatOrNull()?.coerceIn(0f, 200f) ?: 0f
                applyParaStyle(ParaStyle(align, lineSpacing, indent, before, after))
            }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { refocusTextBox() }
            .show()
    }

    /** 小输入框（用于自定义行距 / 缩进） */
    private fun askNumber(title: String, hint: String, current: Float, onDone: (Float?) -> Unit) {
        val d = resources.displayMetrics.density
        val et = EditText(this).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(if (current % 1f == 0f) current.toInt().toString() else current.toString())
            setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), 0)
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(et)
            .setPositiveButton("确定") { _, _ -> onDone(et.text?.toString()?.toFloatOrNull()) }
            .setNegativeButton(R.string.cancel) { _, _ -> onDone(null) }
            .show()
    }

    /** 当前光标/选区所在段落的样式 */
    private fun currentParaStyle(): ParaStyle {
        val id = selectedId ?: return ParaStyle()
        val box = currentPage.texts.firstOrNull { it.id == id } ?: return ParaStyle()
        box.pendingPara?.let { return it }
        val pos = boxViews[id]?.selectionStart ?: 0
        return box.paraStyleOf(box.paragraphIndexAt(pos))
    }

    /**
     * 应用排版。
     * - **有选区**：只改选中覆盖的段落
     * - **无选区**：不动已有文字，只记录「之后的输入」用的段落样式
     *   （当前段落如果还是空的，立即生效，否则看着像没反应）
     */
    private fun applyParaStyle(style: ParaStyle) {
        val id = selectedId ?: return
        val box = currentPage.texts.firstOrNull { it.id == id } ?: return
        val et = boxViews[id]
        val selS = et?.selectionStart ?: 0
        val selE = et?.selectionEnd ?: 0
        val hasSelection = selS >= 0 && selE >= 0 && selS != selE

        val updated = if (hasSelection) {
            val from = box.paragraphIndexAt(minOf(selS, selE))
            val to = box.paragraphIndexAt((maxOf(selS, selE) - 1).coerceAtLeast(0))
            val list = box.normalizedParaStyles().toMutableList()
            for (i in from..to) list[i] = style
            box.copy(paraStyles = list, pendingPara = null)
        } else {
            val cur = box.paragraphIndexAt(selS)
            val list = box.normalizedParaStyles().toMutableList()
            if (box.paragraphRange(cur).isEmpty()) list[cur] = style
            box.copy(paraStyles = list, pendingPara = style)
        }

        updateCurrentPage(
            currentPage.copy(texts = currentPage.texts.map { if (it.id == id) updated else it })
        )
        syncStyleControls(updated)
    }

    /** 当前光标/选区处的样式 */
    private fun currentStyle(): RunStyle {
        val id = selectedId ?: return RunStyle()
        val box = currentPage.texts.firstOrNull { it.id == id } ?: return RunStyle()
        box.pendingStyle?.let { return it }
        val et = boxViews[id]
        val pos = (et?.selectionStart ?: 0).coerceIn(0, (box.text.length - 1).coerceAtLeast(0))
        return box.styleAt(pos)
    }

    /**
     * 把样式变换应用到**选区**；没有选区时应用到整个文字框。
     * 这正是「选中部分文字单独调样式」的核心。
     */
    private fun applyStyleToTarget(transform: (RunStyle) -> RunStyle) {
        val id = selectedId ?: return
        val box = currentPage.texts.firstOrNull { it.id == id } ?: return
        val et = boxViews[id]
        val selS = et?.selectionStart ?: 0
        val selE = et?.selectionEnd ?: 0
        val hasSelection = selS >= 0 && selE >= 0 && selS != selE

        val updated = if (hasSelection) {
            // 有选区：只改选中的字符；清掉「输入样式」
            val from = minOf(selS, selE)
            val to = maxOf(selS, selE)
            val newRuns = if (box.text.isEmpty()) box.runs
            else TextRuns.applyToRange(box.text, box.runs, from, to, transform)
            box.copy(runs = newRuns, pendingStyle = null)
        } else {
            // 无选区：**只改后续输入的样式**，不动已有文字
            val cursor = selS.coerceIn(0, box.text.length)
            val cur = box.pendingStyle ?: box.styleAt(cursor)
            box.copy(pendingStyle = transform(cur))
        }

        updateCurrentPage(
            currentPage.copy(texts = currentPage.texts.map { if (it.id == id) updated else it })
        )
        syncStyleControls(updated)
        // 稍后再刷一次，确保对话框 dismiss 引发的焦点变化不会把回显冲掉
        b.root.post { syncStyleControls(updated) }
    }

    private fun showFontDialog() {
        val options = ArrayList<Pair<FontProvider.Family, Int>>()
        val labels = ArrayList<String>()
        FontProvider.Family.entries.forEach { family ->
            FontProvider.weightsOf(family).forEach { w ->
                options.add(family to w)
                labels.add("${family.label}  ${FontProvider.weightLabel(w)}")
            }
        }
        val cur = currentStyle()
        val checked = options.indexOfFirst { it.first == cur.family && it.second == cur.weight }

        AlertDialog.Builder(this)
            .setTitle("字体")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                val (family, weight) = options[which]
                applyStyleToTarget { it.copy(family = family, weight = weight) }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { refocusTextBox() }
            .show()
    }

    private fun showSizeDialog() {
        val cur = currentStyle().sizePt.toInt()
        val labels = commonSizes.map { "$it" } + "自定义…"
        val checked = commonSizes.indexOf(cur)

        AlertDialog.Builder(this)
            .setTitle("字号")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                if (which < commonSizes.size) {
                    applyStyleToTarget { it.copy(sizePt = commonSizes[which].toFloat()) }
                    dialog.dismiss()
                } else {
                    dialog.dismiss()
                    showCustomSizeInput()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showCustomSizeInput() {
        val d = resources.displayMetrics.density
        val et = EditText(this).apply {
            hint = "8 – 72"
            inputType = InputType.TYPE_CLASS_NUMBER
            setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), 0)
        }
        AlertDialog.Builder(this)
            .setTitle("自定义字号")
            .setView(et)
            .setPositiveButton("确定") { _, _ ->
                val v = et.text?.toString()?.toIntOrNull()
                if (v == null || v !in 8..72) {
                    toast("请输入 8 – 72")
                    return@setPositiveButton
                }
                applyStyleToTarget { it.copy(sizePt = v.toFloat()) }
            }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { refocusTextBox() }
            .show()
    }

    private var colorDialog: AlertDialog? = null

    private fun showColorDialog() {
        val d = resources.displayMetrics.density
        val grid = android.widget.GridLayout(this).apply {
            columnCount = 5
            setPadding((12 * d).toInt(), (8 * d).toInt(), (12 * d).toInt(), 0)
        }
        val size = (40 * d).toInt()
        val cellLp = { ->
            android.widget.GridLayout.LayoutParams().apply {
                width = size
                height = size
                setMargins((4 * d).toInt(), (4 * d).toInt(), (4 * d).toInt(), (4 * d).toInt())
            }
        }
        fun addSwatch(color: Int) {
            val cell = View(this).apply {
                layoutParams = cellLp()
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 4f * d
                    setColor(color)
                    setStroke((1 * d).toInt(), 0xFFB0B0B0.toInt())
                }
            }
            cell.setOnClickListener {
                currentColor = color
                applyStyleToTarget { it.copy(colorArgb = color) }
                colorDialog?.dismiss()
            }
            grid.addView(cell)
        }

        palette.forEach { addSwatch(it) }
        // 用过色盘的话，把自定义色也放进调色板方便复用
        customColor?.let { if (it !in palette) addSwatch(it) }

        // 「＋」自定义颜色（复用涂鸦的 HSV 色盘）
        val custom = android.widget.TextView(this).apply {
            layoutParams = cellLp()
            text = "＋"
            gravity = Gravity.CENTER
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(0xFF666666.toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 4f * d
                setColor(0xFFF0F0F0.toInt())
                setStroke((1 * d).toInt(), 0xFFB0B0B0.toInt())
            }
            contentDescription = "自定义颜色"
        }
        custom.setOnClickListener {
            colorDialog?.dismiss()
            showCustomColorDialog()
        }
        grid.addView(custom)
        colorDialog = AlertDialog.Builder(this)
            .setTitle("颜色")
            .setView(grid)
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { refocusTextBox() }
            .create()
        colorDialog?.show()
    }

    /** 自定义颜色（复用涂鸦贴图的 HSV 色盘 + 十六进制输入） */
    private fun showCustomColorDialog() {
        val v = layoutInflater.inflate(R.layout.dialog_hsv_picker, null)
        val picker = v.findViewById<HsvPickerView>(R.id.picker)
        val preview = v.findViewById<View>(R.id.vPreview)
        val etHex = v.findViewById<android.widget.EditText>(R.id.etHex)
        val d = resources.displayMetrics.density
        var updatingFromPicker = false

        fun renderPreview(c: Int) {
            preview.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(c)
                setStroke((2f * d).toInt().coerceAtLeast(1), 0xFF888888.toInt())
            }
        }

        fun toHex(c: Int) = String.format("#%06X", 0xFFFFFF and c)

        fun parseHex(raw: String): Int? {
            val s = raw.trim().removePrefix("#")
            if (s.length != 6) return null
            if (!s.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) return null
            return (0xFF000000.toInt()) or s.toLong(16).toInt()
        }

        fun onPickerColor(c: Int) {
            renderPreview(c)
            updatingFromPicker = true
            etHex.setText(toHex(c))
            etHex.setSelection(etHex.text.length)
            updatingFromPicker = false
            etHex.error = null
        }

        picker.setColor(customColor ?: currentColor)
        picker.onColorChanged = { onPickerColor(it) }
        onPickerColor(picker.currentColor())

        etHex.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (updatingFromPicker) return
                val c = parseHex(s?.toString() ?: "")
                if (c == null) {
                    etHex.error = "格式：RRGGBB（6 位十六进制）"
                } else {
                    etHex.error = null
                    renderPreview(c)
                    picker.setColor(c, notify = false)
                }
            }
        })

        AlertDialog.Builder(this)
            .setTitle("自定义颜色")
            .setView(v)
            .setPositiveButton("使用") { _, _ ->
                val typed = parseHex(etHex.text?.toString() ?: "")
                val c = typed ?: (picker.currentColor() or 0xFF000000.toInt())
                customColor = c
                currentColor = c
                applyStyleToTarget { it.copy(colorArgb = c) }
            }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { refocusTextBox() }
            .show()
    }
    private fun syncStyleControls(box: TextBox) {
        val st = box.pendingStyle ?: if (box.text.isEmpty()) {
            box.runs.firstOrNull()?.style ?: RunStyle()
        } else {
            val et = boxViews[box.id]
            val pos = (et?.selectionStart ?: 0).coerceIn(0, (box.text.length - 1).coerceAtLeast(0))
            box.styleAt(pos)
        }

        // 面板要紧凑：字体只显示「黑体/宋体·字重」，颜色只显示色块
        val shortFamily = when (st.family) {
            FontProvider.Family.SERIF -> "宋体"
            else -> "黑体"
        }
        val weightSuffix = if (st.weight == 400) "" else "·${FontProvider.weightLabel(st.weight)}"
        b.btnFont.text = "$shortFamily$weightSuffix ▾"
        b.btnSize.text = "${st.sizePt.toInt()} ▾"
        b.btnBold.isChecked = st.weight >= 700
        b.btnItalic.isChecked = box.italic
        b.btnColor.icon = colorSquare(st.colorArgb)
        b.btnColor.iconTint = null
        b.btnColor.iconSize = (16 * resources.displayMetrics.density).toInt()
        // 对齐/行距状态移到 contentDescription，按钮文字保持短
        val carePos = boxViews[box.id]?.selectionStart ?: 0
        val ps = box.pendingPara ?: box.paraStyleOf(box.paragraphIndexAt(carePos))
        val alignLabel = when (ps.align) {
            TextAlign.CENTER -> "居中"
            TextAlign.RIGHT -> "右对齐"
            else -> "左对齐"
        }
        val lsText = if (ps.lineSpacing % 1f == 0f) "${ps.lineSpacing.toInt()}.0" else ps.lineSpacing.toString()
        b.btnLayout.contentDescription = "排版：$alignLabel，行距 $lsText"
        currentColor = st.colorArgb
    }

    private fun colorSquare(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 2f * resources.displayMetrics.density
        setColor(color)
        setStroke((1 * resources.displayMetrics.density).toInt(), 0xFF888888.toInt())
    }

    // ================================================================ 图片

    private fun addImage(uri: Uri) {
        if (isReadOnlyPage()) { toast("原 PDF 页只读，请切到白板页"); return }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val f = fileAccess.copyToCache(uri)
                    val probe = com.angler.pdftool.core.image.ImageDecoder.decode(
                        f, maxEdgePx = 64, applyExif = false
                    ).bitmap
                    val w = probe?.width ?: 0
                    val h = probe?.height ?: 0
                    probe?.recycle()
                    if (w <= 0 || h <= 0) error("无法识别的图片")
                    f to (w to h)
                }
            }
            result.fold(
                onSuccess = { (f, dims) ->
                    val (iw, ih) = dims
                    val page = currentPage
                    val wNorm = 0.35f
                    val hNorm = (wNorm * (page.widthPt / page.heightPt) * (ih.toFloat() / iw))
                        .coerceIn(0.02f, 0.95f)
                    val item = ImageItem(source = f, cx = 0.5f, cy = 0.5f, wNorm = wNorm, hNorm = hNorm)
                    updateCurrentPage(page.copy(images = page.images + item))
                    b.canvas.selectImage(item)
                    updatePanels()
                    toast("已插入，可拖动；拖手柄或长按手柄旋转缩放")
                },
                onFailure = { e -> toast(e.message ?: "插入失败") },
            )
        }
    }

    // ================================================================ 动作

    private fun setupActions() {
        b.btnUndo.setOnClickListener { undo() }
        b.btnRedo.setOnClickListener { redo() }
        refreshUndoRedo()
    }

    private fun showPageSizeDialog() {
        if (isReadOnlyPage()) { toast("原 PDF 页尺寸不可修改"); return }
        val page = currentPage
        val cur = PageSizes.labelOf(page.widthPt, page.heightPt)
        val labels = PageSizes.presets.map { p ->
            val w = PageSizes.ptToMm(p.widthPt).toInt()
            val h = PageSizes.ptToMm(p.heightPt).toInt()
            "${p.label}（${w}×${h}mm）"
        } + listOf("切换横竖（当前 $cur）", "自定义…")
        AlertDialog.Builder(this)
            .setTitle("页面尺寸")
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < PageSizes.presets.size -> {
                        val p = PageSizes.presets[which]
                        applyPageSize(p.widthPt, p.heightPt)
                    }
                    which == PageSizes.presets.size -> applyPageSize(page.heightPt, page.widthPt)
                    else -> showCustomPageSizeDialog()
                }
            }
            .show()
    }

    private fun showCustomPageSizeDialog() {
        val d = resources.displayMetrics.density
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), 0)
        }
        val etW = EditText(this).apply {
            hint = "宽 mm"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val etH = EditText(this).apply {
            hint = "高 mm"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        container.addView(etW, android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        container.addView(etH, android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        AlertDialog.Builder(this)
            .setTitle("自定义尺寸（毫米）")
            .setView(container)
            .setPositiveButton("确定") { _, _ ->
                val mmW = etW.text?.toString()?.toFloatOrNull()
                val mmH = etH.text?.toString()?.toFloatOrNull()
                if (mmW == null || mmH == null || mmW <= 0f || mmH <= 0f) {
                    toast("请输入有效尺寸")
                    return@setPositiveButton
                }
                applyPageSize(PageSizes.mmToPt(mmW), PageSizes.mmToPt(mmH))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun applyPageSize(w: Float, h: Float) {
        if (!PageSizes.isValid(w, h)) {
            toast("尺寸超出范围（50–2000 pt）")
            return
        }
        val page = currentPage
        updateCurrentPage(page.copy(widthPt = w, heightPt = h))
        b.canvas.resetZoom()
        render()
    }

    // ================================================================ 导出

    private fun startExport() {
        val page = b.canvas.currentPage()
        if (page?.texts.isNullOrEmpty() && page?.images.isNullOrEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("页面是空的")
                .setMessage("还没有添加任何内容，仍然要导出吗？")
                .setPositiveButton("继续导出") { _, _ -> launchSave() }
                .setNegativeButton(R.string.cancel, null)
                .show()
        } else {
            launchSave()
        }
    }

    private fun launchSave() {
        currentFocus?.clearFocus()
        hideKeyboard()
        createDoc.launch("白板.pdf")
    }

    private fun doExport(targetUri: Uri) {
        val doc = document
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                val work = File(fileAccess.cacheDir, "wb_${System.currentTimeMillis()}.pdf")
                try {
                    val mem = MemoryProfile.pick(
                        totalBytes = 0L,
                        scratchDir = fileAccess.scratchDir,
                        mode = SettingsStore.memoryMode,
                        scratchLimit = SettingsStore.scratchLimit,
                    )
                    val res = WhiteboardExporter.export(applicationContext, doc, work, mem)
                    if (!res.ok) return@withContext res
                    runCatching {
                        fileAccess.openOutput(targetUri).use { o ->
                            work.inputStream().use { i -> i.copyTo(o) }
                        }
                        WhiteboardExporter.Result(true, pageCount = res.pageCount)
                    }.getOrElse { WhiteboardExporter.Result(false, it.message) }
                } finally {
                    runCatching { work.delete() }
                }
            }
            if (r.ok) {
                AlertDialog.Builder(this@WhiteboardActivity)
                    .setTitle("导出成功")
                    .setMessage("已导出 ${r.pageCount} 页")
                    .setPositiveButton(R.string.ok, null)
                    .show()
            } else {
                AlertDialog.Builder(this@WhiteboardActivity)
                    .setTitle("导出失败")
                    .setMessage(r.message ?: "未知错误")
                    .setPositiveButton(R.string.ok, null)
                    .show()
            }
        }
    }

    // ================================================================ 工具

    private fun showKeyboard(v: View) {
        val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.showSoftInput(v, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(b.canvasArea.windowToken, 0)
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}