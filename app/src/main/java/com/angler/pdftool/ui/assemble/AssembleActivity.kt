package com.angler.pdftool.ui.assemble

import kotlin.coroutines.resume
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.angler.pdftool.R
import com.angler.pdftool.core.checkpoint.OverwriteJournal
import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.core.pdf.HAlign
import com.angler.pdftool.core.pdf.MergeResult
import com.angler.pdftool.core.pdf.PageMerger
import com.angler.pdftool.core.pdf.PdfOpen
import com.angler.pdftool.core.pdf.PdfError
import com.angler.pdftool.core.pdf.PageRef
import com.angler.pdftool.core.pdf.PageThumbnailer
import com.angler.pdftool.core.pdf.ScaleMode
import com.angler.pdftool.core.pdf.SizeBase
import com.angler.pdftool.core.pdf.SizeStrategy
import com.angler.pdftool.core.pdf.VAlign
import com.angler.pdftool.databinding.ActivityAssembleBinding
import com.angler.pdftool.ui.reader.PdfReaderActivity
import com.tom_roush.pdfbox.pdmodel.PDDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 功能区 1：页面组装。
 *
 * 两阶段流程（反馈 #5）：
 *   阶段 1 文件列表  → 勾选要处理的文件（全选 / 取消全选 / 逐个勾选）
 *   阶段 2 页面预览  → 拼接 / 删页 / 取页
 *
 * 取页按点击顺序编号并导出（反馈 #6）。
 */
class AssembleActivity : AppCompatActivity() {

    private lateinit var b: ActivityAssembleBinding
    private lateinit var fileAccess: FileAccess

    private data class Doc(val uri: Uri, val file: File, val name: String, val pages: Int)

    private enum class Stage { FILE_LIST, PREVIEW }
    private enum class Mode { MERGE, DELETE, EXTRACT }

    private var stage = Stage.FILE_LIST
    private var mode = Mode.MERGE

    private val docs = mutableListOf<Doc>()
    /** 勾选的文件 key（uri toString），保持添加顺序 */
    private val checked = linkedSetOf<String>()

    private val allPages = mutableListOf<PageItem>()
    /** 已选页索引，**有序** = 点击顺序（#6 的关键） */
    private val selected = linkedSetOf<Int>()
    /** 源文件 → 序号（用于提示文案里区分「哪个文件的第几页」） */
    private val sourceOrdinal = mutableMapOf<File, Int>()
    /** 源文件 → 简称（文件名前 6 字符） */
    private val sourceShortName = mutableMapOf<File, String>()

    private val thumbnailers = mutableMapOf<File, PageThumbnailer>()

    private lateinit var docAdapter: DocAdapter
    private lateinit var pageAdapter: PageAdapter

    // 待导出状态
    private var mergePages: List<PageRef> = emptyList()
    private val checkpointStore by lazy { com.angler.pdftool.core.checkpoint.CheckpointStore(fileAccess) }
    /** 续传会话（非空表示这次导出要接着上次做） */
    private var resumeSession: com.angler.pdftool.core.checkpoint.CheckpointStore.Session? = null
    private var mergeStrategy: SizeStrategy = SizeStrategy()

    private val openDocs = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> if (uris.isNotEmpty()) loadDocs(uris) }

    private val createDoc = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri -> if (uri != null) doExport(uri, overwrite = false) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityAssembleBinding.inflate(layoutInflater)
        setContentView(b.root)
        supportActionBar?.title = "页面组装"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        fileAccess = FileAccess(this)

        docAdapter = DocAdapter(onToggle = { index, isChecked ->
            val doc = docs.getOrNull(index) ?: return@DocAdapter
            val key = doc.uri.toString()
            if (isChecked) checked.add(key) else checked.remove(key)
            refreshFileList()
        })
        b.rvDocs.layoutManager = LinearLayoutManager(this)
        b.rvDocs.adapter = docAdapter

        pageAdapter = PageAdapter(onToggle = { pos -> togglePage(pos) }, thumbProvider = ::thumb)
        b.rvPages.layoutManager = GridLayoutManager(this, 3)
        b.rvPages.adapter = pageAdapter

        b.btnAddFiles.setOnClickListener { openDocs.launch(arrayOf("*/*")) }
        b.btnSelectAll.setOnClickListener {
            checked.clear()
            docs.forEach { checked.add(it.uri.toString()) }
            refreshFileList()
        }
        b.btnUnselectAll.setOnClickListener {
            checked.clear()
            refreshFileList()
        }
        b.btnGoPreview.setOnClickListener { enterPreview() }
        b.btnBackToList.setOnClickListener { backToList() }
        b.btnClearSel.setOnClickListener {
            selected.clear()
            refreshPages()
        }
        b.btnExport.setOnClickListener { startExport() }

        b.tgMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            mode = when (checkedId) {
                R.id.btnModeDelete -> Mode.DELETE
                R.id.btnModeExtract -> Mode.EXTRACT
                else -> Mode.MERGE
            }
            selected.clear()
            refreshPages()
        }

        showStage(Stage.FILE_LIST)
        refreshFileList()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    override fun onDestroy() {
        thumbnailers.values.forEach { runCatching { it.close() } }
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 阶段切换

    private fun showStage(s: Stage) {
        stage = s
        b.vFileList.visibility = if (s == Stage.FILE_LIST) View.VISIBLE else View.GONE
        b.vPreview.visibility = if (s == Stage.PREVIEW) View.VISIBLE else View.GONE
        updateModeAvailability()
        if (s == Stage.FILE_LIST) refreshFileList() else refreshPages()
    }

    private fun enterPreview() {
        if (checked.isEmpty()) {
            toast("请至少勾选一个文件")
            return
        }
        rebuildPages()
        showStage(Stage.PREVIEW)
    }

    private fun backToList() {
        selected.clear()
        showStage(Stage.FILE_LIST)
    }

    /**
     * 模式可用性（反馈 #5）：
     *  - 阶段 1：只有「拼接」可用
     *  - 阶段 2：单文件三种都可用；多文件时「删页」不可用
     */
    private fun updateModeAvailability() {
        val inList = stage == Stage.FILE_LIST
        b.btnModeMerge.isEnabled = true
        b.btnModeDelete.isEnabled = !inList && checked.size == 1
        b.btnModeExtract.isEnabled = !inList

        if (mode == Mode.DELETE && !b.btnModeDelete.isEnabled) {
            b.tgMode.check(R.id.btnModeMerge)
        }
    }

    // ---------------------------------------------------------------- 文件列表

    private fun loadDocs(uris: List<Uri>) {
        setBusy(true)
        lifecycleScope.launch {
            data class Outcome(
                val doc: Doc?,
                val name: String,
                val uri: Uri,
                val locked: Boolean,
                val broken: Boolean,
            )

            val outcomes = withContext(Dispatchers.IO) {
                uris.map { uri ->
                    val key = uri.toString()
                    if (docs.any { it.uri.toString() == key }) {
                        return@map Outcome(null, "", uri, false, false)
                    }
                    val name = fileAccess.queryMeta(uri)?.displayName ?: "未命名.pdf"
                    try {
                        val file = fileAccess.copyToCache(uri)
                        when (PdfOpen.probe(file)) {
                            PdfOpen.LockState.NEED_PASSWORD ->
                                Outcome(null, name, uri, locked = true, broken = false)
                            PdfOpen.LockState.BROKEN ->
                                Outcome(null, name, uri, locked = false, broken = true)
                            PdfOpen.LockState.OK -> {
                                val pages = PDDocument.load(file).use { it.numberOfPages }
                                if (pages <= 0) Outcome(null, name, uri, false, true)
                                else Outcome(Doc(uri, file, name, pages), name, uri, false, false)
                            }
                        }
                    } catch (e: Throwable) {
                        Outcome(null, name, uri, locked = PdfError.isPasswordError(e), broken = !PdfError.isPasswordError(e))
                    }
                }.filter { it.name.isNotEmpty() }
            }

            val added = outcomes.mapNotNull { it.doc }
            docs += added
            added.forEach { checked.add(it.uri.toString()) }
            setBusy(false)
            if (stage == Stage.PREVIEW) rebuildPages()
            showStage(stage)

            val locked = outcomes.filter { it.locked }
            val broken = outcomes.filter { it.broken }
            when {
                locked.isNotEmpty() -> {
                    val names = locked.take(5).joinToString("\n") { "· ${it.name}" } +
                        if (locked.size > 5) "\n… 等 ${locked.size} 个" else ""
                    AlertDialog.Builder(this@AssembleActivity)
                        .setTitle("有 ${locked.size} 个文件需要密码")
                        .setMessage("$names\n\n${PdfError.HINT_GO_DECRYPT}")
                        .setPositiveButton("去解密") { _, _ ->
                            startActivity(
                                Intent(this@AssembleActivity, com.angler.pdftool.ui.security.DecryptActivity::class.java)
                                    .putExtra(
                                        com.angler.pdftool.ui.security.DecryptActivity.EXTRA_URI,
                                        locked.first().uri.toString(),
                                    ),
                            )
                        }
                        .setNegativeButton("知道了", null)
                        .show()
                }
                added.isEmpty() -> toast("没有成功读取任何 PDF")
                broken.isNotEmpty() -> toast("${broken.size} 个文件无法读取（可能已损坏）")
            }
        }
    }

    private fun refreshFileList() {
        val rows = docs.map { d ->
            DocRow(
                key = d.uri.toString(),
                name = d.name,
                pages = d.pages,
                sizeBytes = d.file.length(),
                checked = checked.contains(d.uri.toString()),
            )
        }
        docAdapter.submit(rows)

        b.tvListTitle.text = "已添加文件（${docs.size}）"
        b.btnGoPreview.isEnabled = checked.isNotEmpty()
        b.btnSelectAll.isEnabled = docs.isNotEmpty()
        b.btnUnselectAll.isEnabled = checked.isNotEmpty()

        b.tvHint.text = when {
            docs.isEmpty() -> "还没有添加文件"
            else -> "勾选 ${checked.size} / ${docs.size} 个文件 · 共 " +
                "${docs.filter { checked.contains(it.uri.toString()) }.sumOf { it.pages }} 页"
        }
    }

    // ---------------------------------------------------------------- 页面预览

    private fun rebuildPages() {
        allPages.clear()
        sourceOrdinal.clear()
        sourceShortName.clear()
        val checkedDocs = docs.filter { checked.contains(it.uri.toString()) }
        checkedDocs.forEachIndexed { i, d ->
            sourceOrdinal[d.file] = i
            sourceShortName[d.file] = d.name.removeSuffix(".pdf").take(6)
            for (p in 0 until d.pages) {
                allPages += PageItem(
                    source = d.file,
                    sourceName = d.name,
                    pageIndex = p,
                    label = "${d.name} P${p + 1}",
                    lengthBytes = d.file.length(),
                )
            }
        }
        selected.clear()
        refreshPages()
    }

    /** 页在提示文案里的短标识：单文件用 "P3"，多文件用 "文1-P3" */
    private fun pageTag(index: Int): String {
        val item = allPages.getOrNull(index) ?: return "?"
        val multi = sourceOrdinal.size > 1
        val p = "P${item.pageIndex + 1}"
        return if (!multi) p
        else "文${(sourceOrdinal[item.source] ?: 0) + 1}-$p"
    }

    private fun refreshPages() {
        val selectable = stage == Stage.PREVIEW && mode != Mode.MERGE
        pageAdapter.submit(
            allPages,
            selected.toList(),
            selectable,
            mode == Mode.EXTRACT,
        )
        b.btnClearSel.visibility = if (selectable && selected.isNotEmpty()) View.VISIBLE else View.GONE

        b.tvHint.text = when {
            allPages.isEmpty() -> "没有页面"
            mode == Mode.MERGE -> "共 ${allPages.size} 页 · 将按文件顺序拼接"
            mode == Mode.DELETE -> "共 ${allPages.size} 页 · 已选 ${selected.size} 页将删除，" +
                "保留 ${allPages.size - selected.size} 页"
            else -> {
                if (selected.isEmpty()) {
                    "共 ${allPages.size} 页 · 请点击页面选择要提取的页（按点击顺序导出）"
                } else {
                    val order = selected.take(6).joinToString(" → ") { idx -> pageTag(idx) }
                    val more = if (selected.size > 6) " …" else ""
                    "共 ${allPages.size} 页 · 已选 ${selected.size} 页 · 导出顺序：$order$more"
                }
            }
        }
        b.btnExport.isEnabled = stage == Stage.PREVIEW && computeOutputPages().isNotEmpty()
    }

    private fun togglePage(pos: Int) {
        if (mode == Mode.MERGE) return
        // LinkedHashSet：加入时保持点击顺序，取消时自动移除
        if (!selected.add(pos)) selected.remove(pos)
        refreshPages()
    }

    private fun thumb(file: File, page: Int): Bitmap? = runCatching {
        val t = thumbnailers.getOrPut(file) { PageThumbnailer().also { it.open(file) } }
        t.render(page, 150)
    }.getOrNull()

    // ---------------------------------------------------------------- 导出

    private fun computeOutputPages(): List<PageRef> = when (mode) {
        Mode.MERGE -> allPages.map { PageRef(it.source, it.pageIndex, it.sourceName) }

        Mode.DELETE -> allPages
            .filterIndexed { i, _ -> !selected.contains(i) }
            .map { PageRef(it.source, it.pageIndex, it.sourceName) }

        // 取页：严格按用户点击顺序
        Mode.EXTRACT -> selected.mapNotNull { allPages.getOrNull(it) }
            .map { PageRef(it.source, it.pageIndex, it.sourceName) }
    }

    private fun startExport() {
        mergePages = computeOutputPages()
        if (mergePages.isEmpty()) {
            toast(
                when (mode) {
                    Mode.DELETE -> "所有页都被删除了，请少选几页"
                    Mode.EXTRACT -> "请先选择要提取的页"
                    else -> "没有可导出的页"
                }
            )
            return
        }
        val distinctSources = mergePages.map { it.source }.distinct()
        val canOverwrite = distinctSources.size == 1

        val msg = buildString {
            append("共 ").append(mergePages.size).append(" 页，来自 ")
            append(distinctSources.size).append(" 个文件")
            if (distinctSources.size > 1) append("\n\n「每个文件分别存」可以逐个决定另存还是覆盖。")
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("导出设置")
            .setMessage(msg)
            .setPositiveButton("合并另存") { _, _ -> chooseSizeStrategyThenCreate() }
            .setNeutralButton("覆盖原文件") { _, _ ->
                if (!canOverwrite) toast("多文件合并无法覆盖原文件，请改用合并另存或分别保存")
                else chooseSizeStrategyThenOverwrite(distinctSources.first())
            }
            .setNegativeButton(R.string.cancel, null)

        // 多文件时才提供「逐个决定」
        if (distinctSources.size >= 2) {
            builder.setNegativeButton("每个文件分别存") { _, _ -> startPerFileSave() }
            // AlertDialog 只有三个按钮位，取消并入消息区
        }
        builder.show()
    }

    private fun chooseSizeStrategyThenCreate() {
        showSizeDialog { strategy ->
            mergeStrategy = strategy
            withResumeCheck { createDoc.launch(defaultName()) }
        }
    }

    /**
     * 续传检查：若存在与本次任务（页列表 + 尺寸策略）匹配的未完成检查点，
     * 询问「继续上次 / 从头开始」。没有则直接执行。
     */
    private fun withResumeCheck(action: () -> Unit) {
        val sig = checkpointStore.signatureOf(mergePages, mergeStrategy)
        val pending = checkpointStore.findPending(sig)
        if (pending == null) {
            resumeSession = null
            action()
            return
        }
        val m = pending.manifest
        AlertDialog.Builder(this)
            .setTitle("发现未完成的导出")
            .setMessage(
                "上次导出到 ${m.importedCount}/${m.totalPages} 页时中断。\n\n" +
                    "「继续上次」会从断点接着做，前面的页不重做。\n" +
                    "「从头开始」会丢弃上次进度。"
            )
            .setPositiveButton("继续上次") { _, _ ->
                resumeSession = pending
                action()
            }
            .setNeutralButton("从头开始") { _, _ ->
                checkpointStore.discard(pending)
                resumeSession = null
                action()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun chooseSizeStrategyThenOverwrite(src: File) {
        showSizeDialog { strategy ->
            mergeStrategy = strategy
            val doc = docs.firstOrNull { it.file == src } ?: return@showSizeDialog
            if (!fileAccess.canWrite(doc.uri)) {
                toast("原文件只读，无法覆盖，请改用另存")
                return@showSizeDialog
            }
            withResumeCheck {
                AlertDialog.Builder(this)
                    .setTitle("确认覆盖？")
                    .setMessage("「${doc.name}」将被替换。\n已自动备份，失败可恢复。")
                    .setPositiveButton("确认覆盖") { _, _ -> doExport(doc.uri, overwrite = true) }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun defaultName(): String {
        val base = docs.firstOrNull { checked.contains(it.uri.toString()) }
            ?.name?.removeSuffix(".pdf") ?: "output"
        return "${base}_已处理.pdf"
    }

    private fun doExport(targetUri: Uri, overwrite: Boolean) {
        val pages = mergePages
        val strategy = mergeStrategy
        val resume = resumeSession
        resumeSession = null
        setBusy(true)

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val work = File(fileAccess.cacheDir, "export_${System.currentTimeMillis()}.pdf")
                // 续传则复用原会话，否则新建检查点
                val session = resume ?: checkpointStore.begin(pages, strategy)
                try {
                    val r = PageMerger(fileAccess).merge(
                        pages = pages,
                        strategy = strategy,
                        output = work,
                        resumeFrom = if (resume != null) session.partialFile else null,
                        startIndex = if (resume != null) session.manifest.nextIndex else 0,
                        onCheckpoint = { doc, done, next ->
                            // 每完成一段就落盘：进程被杀后能从这里续
                            checkpointStore.save(session, doc, done, next)
                        },
                    )
                    // 合并失败：保留检查点，用户下次可以继续
                    if (!r.ok) return@withContext r

                    val final = writeResult(work, targetUri, overwrite, r)
                    if (final.ok) checkpointStore.complete(session)
                    final
                } finally {
                    runCatching { work.delete() }
                }
            }
            setBusy(false)
            if (result.ok) showSuccess(result, targetUri) else showFailure(result)
        }
    }

    /** 把合并结果写到目标位置（含覆盖的安全流程） */
    private fun writeResult(
        work: File,
        targetUri: Uri,
        overwrite: Boolean,
        r: MergeResult,
    ): MergeResult {
        if (!overwrite) {
            fileAccess.openOutput(targetUri).use { o ->
                work.inputStream().use { i -> i.copyTo(o) }
            }
            return r
        }

        val backup = File(fileAccess.backupDir, "backup_${System.currentTimeMillis()}.pdf")
        // 先写 journal（在动原文件之前）：进程若在这之后被杀，下次启动能识别并恢复
        OverwriteJournal.begin(applicationContext, targetUri, backup, expectedPages = r.pageCount)
        runCatching {
            contentResolver.openInputStream(targetUri)?.use { i ->
                backup.outputStream().use { o -> i.copyTo(o) }
            }
        }

        return try {
            fileAccess.openOutput(targetUri).use { o ->
                work.inputStream().use { i -> i.copyTo(o) }
            }
            val check = runCatching {
                contentResolver.openInputStream(targetUri)?.use { i ->
                    PDDocument.load(i).use { it.numberOfPages }
                }
            }.getOrNull()
            if (check != r.pageCount) {
                restoreFromBackup(backup, targetUri)
                OverwriteJournal.commit(applicationContext)
                MergeResult(false, 0, 0, r.inputBytes, "覆盖后回读校验失败，已从备份恢复")
            } else {
                OverwriteJournal.commit(applicationContext)
                runCatching { backup.delete() }
                r
            }
        } catch (e: Throwable) {
            restoreFromBackup(backup, targetUri)
            OverwriteJournal.commit(applicationContext)
            MergeResult(false, 0, 0, r.inputBytes, "覆盖失败：${e.message}（已从备份恢复）")
        }
    }
    // ================================================================
    // 保存三选项之「每个文件分别存」（含逐个决定 / 记住选择 / 撤销覆盖）
    // ================================================================

    private val pickOutDir = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            com.angler.pdftool.core.settings.SettingsStore.lastOutTreeUri = treeUri.toString()
            // 持久化授权，下次重启仍可用
            runCatching {
                contentResolver.takePersistableUriPermission(
                    treeUri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            runPerFileSave(treeUri)
        }
    }

    private fun startPerFileSave() {
        showSizeDialog { strategy ->
            mergeStrategy = strategy
            resumeSession = null
            val last = com.angler.pdftool.core.settings.SettingsStore.lastOutTreeUri
            if (last != null) {
                AlertDialog.Builder(this)
                    .setTitle("输出目录")
                    .setMessage("沿用上次选择的输出目录？")
                    .setPositiveButton("沿用") { _, _ -> runPerFileSave(Uri.parse(last)) }
                    .setNeutralButton("重新选择") { _, _ -> pickOutDir.launch(null) }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            } else {
                toast("请选择输出目录")
                pickOutDir.launch(null)
            }
        }
    }

    private fun runPerFileSave(treeUri: Uri) {
        // 按源文件分组，保持首次出现顺序
        val groups = LinkedHashMap<File, MutableList<PageRef>>()
        mergePages.forEach { ref -> groups.getOrPut(ref.source) { mutableListOf() }.add(ref) }
        if (groups.isEmpty()) return

        setBusy(true)
        lifecycleScope.launch {
            val outcomes = mutableListOf<PerFileOutcome>()
            var remembered: SaveAction? = null
            try {
                for ((srcFile, refs) in groups) {
                    val doc = docs.firstOrNull { it.file == srcFile }
                    val displayName = doc?.name ?: srcFile.name
                    val canOverwrite = doc != null && fileAccess.canWrite(doc.uri)

                    var action = remembered
                    if (action == null) {
                        val answer = askSaveAction(displayName, refs.size, canOverwrite) ?: break
                        action = answer.first
                        if (answer.second) remembered = action
                    }
                    if (action == SaveAction.OVERWRITE && !canOverwrite) action = SaveAction.SAVE_AS

                    outcomes += processOneFile(srcFile, refs, doc, action, treeUri)
                }
            } finally {
                setBusy(false)
                if (outcomes.isNotEmpty()) showPerFileSummary(outcomes)
            }
        }
    }

    /** 弹「这个文件怎么保存」对话框；返回 (动作, 是否记住) ；null = 取消整个流程 */
    private suspend fun askSaveAction(
        name: String,
        pageCount: Int,
        canOverwrite: Boolean,
    ): Pair<SaveAction, Boolean>? = kotlinx.coroutines.suspendCancellableCoroutine { cont ->
        val v = layoutInflater.inflate(R.layout.dialog_per_file_save, null)
        val tvFile = v.findViewById<android.widget.TextView>(R.id.tvFile)
        val tvInfo = v.findViewById<android.widget.TextView>(R.id.tvInfo)
        val rg = v.findViewById<android.widget.RadioGroup>(R.id.rgAction)
        val rbOverwrite = v.findViewById<android.widget.RadioButton>(R.id.rbOverwrite)
        val cbRemember = v.findViewById<android.widget.CheckBox>(R.id.cbRemember)

        tvFile.text = name
        tvInfo.text = "$pageCount 页" + if (canOverwrite) "" else "　·　只读，无法覆盖"
        if (!canOverwrite) {
            rbOverwrite.isEnabled = false
            if (rg.checkedRadioButtonId == R.id.rbOverwrite) rg.check(R.id.rbSaveAs)
        }

        AlertDialog.Builder(this)
            .setTitle("这个文件怎么保存？")
            .setView(v)
            .setPositiveButton(R.string.ok) { _, _ ->
                val action = when (rg.checkedRadioButtonId) {
                    R.id.rbOverwrite -> SaveAction.OVERWRITE
                    R.id.rbSkip -> SaveAction.SKIP
                    else -> SaveAction.SAVE_AS
                }
                if (cont.isActive) cont.resume(action to cbRemember.isChecked)
            }
            .setNegativeButton(R.string.cancel) { _, _ ->
                if (cont.isActive) cont.resume(null)
            }
            .setOnCancelListener {
                if (cont.isActive) cont.resume(null)
            }
            .show()
    }

    private suspend fun processOneFile(
        srcFile: File,
        refs: List<PageRef>,
        doc: Doc?,
        action: SaveAction,
        treeUri: Uri,
    ): PerFileOutcome {
        val displayName = doc?.name ?: srcFile.name
        return withContext(Dispatchers.IO) {
            val work = File(fileAccess.cacheDir, "perfile_${System.currentTimeMillis()}.pdf")
            try {
                if (action == SaveAction.SKIP) {
                    return@withContext PerFileOutcome(displayName, SaveAction.SKIP)
                }
                val r = PageMerger(fileAccess).merge(refs, mergeStrategy, work)
                if (!r.ok) {
                    return@withContext PerFileOutcome(displayName, action, error = r.message)
                }

                if (action == SaveAction.SAVE_AS) {
                    val outName = displayName.removeSuffix(".pdf").removeSuffix(".PDF") + "_已处理.pdf"
                    val parent = DocumentsContract.buildDocumentUriUsingTree(
                        treeUri, DocumentsContract.getTreeDocumentId(treeUri)
                    )
                    val newUri = DocumentsContract.createDocument(
                        contentResolver, parent, "application/pdf", outName
                    ) ?: return@withContext PerFileOutcome(
                        displayName, action, error = "无法在输出目录创建文件"
                    )
                    fileAccess.openOutput(newUri).use { o ->
                        work.inputStream().use { it.copyTo(o) }
                    }
                    PerFileOutcome(displayName, action, outputName = outName)
                } else {
                    // 覆盖：journal → 备份 → 写入 → 回读校验
                    val uri = doc!!.uri
                    val backup = File(fileAccess.backupDir, "backup_${System.currentTimeMillis()}.pdf")
                    OverwriteJournal.begin(applicationContext, uri, backup, expectedPages = r.pageCount)
                    runCatching {
                        contentResolver.openInputStream(uri)?.use { i ->
                            backup.outputStream().use { o -> i.copyTo(o) }
                        }
                    }
                    try {
                        fileAccess.openOutput(uri).use { o ->
                            work.inputStream().use { i -> i.copyTo(o) }
                        }
                        val check = runCatching {
                            contentResolver.openInputStream(uri)?.use { i ->
                                PDDocument.load(i).use { it.numberOfPages }
                            }
                        }.getOrNull()
                        if (check != r.pageCount) {
                            restoreFromBackup(backup, uri)
                            OverwriteJournal.commit(applicationContext)
                            PerFileOutcome(displayName, action, error = "回读校验失败，已从备份恢复")
                        } else {
                            OverwriteJournal.commit(applicationContext)
                            PerFileOutcome(displayName, action, outputName = displayName, backup = backup)
                        }
                    } catch (e: Throwable) {
                        restoreFromBackup(backup, uri)
                        OverwriteJournal.commit(applicationContext)
                        PerFileOutcome(displayName, action, error = "覆盖失败：${e.message}（已恢复）")
                    }
                }
            } finally {
                runCatching { work.delete() }
            }
        }
    }

    private fun showPerFileSummary(outcomes: List<PerFileOutcome>) {
        val saved = outcomes.filter { it.action == SaveAction.SAVE_AS && it.error == null }
        val overwritten = outcomes.filter { it.action == SaveAction.OVERWRITE && it.error == null }
        val skipped = outcomes.filter { it.action == SaveAction.SKIP }
        val failed = outcomes.filter { it.error != null }

        val msg = buildString {
            if (saved.isNotEmpty()) {
                append("✅ 另存 ").append(saved.size).append(" 个\n")
                saved.forEach { append("　· ").append(it.outputName).append('\n') }
            }
            if (overwritten.isNotEmpty()) {
                append("\n✅ 覆盖 ").append(overwritten.size).append(" 个\n")
                overwritten.forEach { append("　· ").append(it.sourceName).append('\n') }
            }
            if (skipped.isNotEmpty()) {
                append("\n⏭ 跳过 ").append(skipped.size).append(" 个\n")
                skipped.forEach { append("　· ").append(it.sourceName).append('\n') }
            }
            if (failed.isNotEmpty()) {
                append("\n❌ 失败 ").append(failed.size).append(" 个\n")
                failed.forEach { append("　· ").append(it.sourceName).append("：").append(it.error).append('\n') }
            }
        }.trim().ifEmpty { "没有处理任何文件" }

        val builder = AlertDialog.Builder(this)
            .setTitle("处理完成")
            .setMessage(msg)
        if (overwritten.isNotEmpty()) {
            builder.setPositiveButton("撤销全部覆盖") { _, _ -> undoOverwrites(overwritten) }
            builder.setNegativeButton(R.string.close, null)
        } else {
            builder.setPositiveButton(R.string.close, null)
        }
        builder.show()
    }

    /** 撤销：把所有被覆盖的文件从备份还原 */
    private fun undoOverwrites(list: List<PerFileOutcome>) {
        setBusy(true)
        lifecycleScope.launch {
            val restored = withContext(Dispatchers.IO) {
                var n = 0
                for (o in list) {
                    val backup = o.backup
                    val doc = docs.firstOrNull { it.name == o.sourceName }
                    if (backup == null || doc == null || !backup.exists()) continue
                    val ok = runCatching {
                        fileAccess.openOutput(doc.uri).use { out ->
                            backup.inputStream().use { it.copyTo(out) }
                        }
                        backup.delete()
                        true
                    }.getOrDefault(false)
                    if (ok) n++
                }
                n
            }
            setBusy(false)
            AlertDialog.Builder(this@AssembleActivity)
                .setTitle("撤销完成")
                .setMessage("已还原 $restored / ${list.size} 个文件")
                .setPositiveButton(R.string.ok, null)
                .show()
        }
    }
    private fun restoreFromBackup(backup: File, targetUri: Uri) {
        runCatching {
            if (backup.exists()) {
                fileAccess.openOutput(targetUri).use { o ->
                    backup.inputStream().use { i -> i.copyTo(o) }
                }
            }
        }
    }

    /** 成功对话框（反馈 #2）：预览 / 所在目录 / 关闭 */
    private fun showSuccess(result: MergeResult, targetUri: Uri) {
        AlertDialog.Builder(this)
            .setTitle("导出成功")
            .setMessage("${result.pageCount} 页 · ${fmt(result.outputBytes)}\n源 ${fmt(result.inputBytes)}")
            .setPositiveButton("预览") { _, _ -> previewFile(targetUri) }
            .setNeutralButton("所在目录") { _, _ -> openParentFolder(targetUri) }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun showFailure(result: MergeResult) {
        AlertDialog.Builder(this)
            .setTitle("导出失败")
            .setMessage(result.message ?: "未知错误")
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    // ---------------------------------------------------------------- #2 打开

    private fun previewFile(uri: Uri) {
        runCatching {
            startActivity(
                Intent(this, PdfReaderActivity::class.java)
                    .putExtra(PdfReaderActivity.EXTRA_URI, uri.toString())
                    .putExtra(PdfReaderActivity.EXTRA_TITLE, "导出结果")
            )
        }.onFailure { toast("无法打开预览：${it.message}") }
    }

    private fun openParentFolder(uri: Uri) {
        val ok = runCatching {
            val authority = uri.authority ?: error("无 authority")
            val docId = DocumentsContract.getDocumentId(uri)
            val parentId = docId.substringBeforeLast('/', "")
            require(parentId.isNotEmpty()) { "无上级目录" }
            val parentUri = DocumentsContract.buildDocumentUri(authority, parentId)
            startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(parentUri, DocumentsContract.Document.MIME_TYPE_DIR)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            )
        }.isSuccess
        if (!ok) toast("无法跳转到所在目录，请用文件管理器查看")
    }

    // ---------------------------------------------------------------- 尺寸策略

    private fun showSizeDialog(onOk: (SizeStrategy) -> Unit) {
        val view = layoutInflater.inflate(R.layout.dialog_size_strategy, null)
        val rgBase = view.findViewById<android.widget.RadioGroup>(R.id.rgBase)
        val rgH = view.findViewById<android.widget.RadioGroup>(R.id.rgH)
        val rgV = view.findViewById<android.widget.RadioGroup>(R.id.rgV)
        val rgScale = view.findViewById<android.widget.RadioGroup>(R.id.rgScale)

        AlertDialog.Builder(this)
            .setTitle("页面尺寸")
            .setView(view)
            .setPositiveButton(R.string.ok) { _, _ ->
                val base = when (rgBase.checkedRadioButtonId) {
                    R.id.rbMin -> SizeBase.MIN
                    R.id.rbMax -> SizeBase.MAX
                    else -> SizeBase.KEEP
                }
                val h = when (rgH.checkedRadioButtonId) {
                    R.id.rbHLeft -> HAlign.LEFT
                    R.id.rbHRight -> HAlign.RIGHT
                    else -> HAlign.CENTER
                }
                val v = when (rgV.checkedRadioButtonId) {
                    R.id.rbVTop -> VAlign.TOP
                    R.id.rbVBottom -> VAlign.BOTTOM
                    else -> VAlign.CENTER
                }
                val s = if (rgScale.checkedRadioButtonId == R.id.rbStretch) {
                    ScaleMode.STRETCH
                } else ScaleMode.FIT
                onOk(SizeStrategy(base, h, v, s))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------------------------------------------------------------- 工具

    private fun setBusy(busy: Boolean) {
        b.pbBusy.visibility = if (busy) View.VISIBLE else View.GONE
        b.btnAddFiles.isEnabled = !busy
        b.btnGoPreview.isEnabled = !busy
        b.btnExport.isEnabled = !busy && stage == Stage.PREVIEW &&
            computeOutputPages().isNotEmpty()
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    private fun fmt(bytes: Long): String = when {
        bytes >= 1L shl 20 -> String.format("%.1f MB", bytes / 1048576.0)
        else -> String.format("%.0f KB", bytes / 1024.0)
    }
}