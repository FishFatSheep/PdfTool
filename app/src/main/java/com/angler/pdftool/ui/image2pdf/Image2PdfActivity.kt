package com.angler.pdftool.ui.image2pdf

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.angler.pdftool.R
import com.angler.pdftool.core.image.ImageDecoder
import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.core.pdf.Image2PdfBuilder
import com.angler.pdftool.core.pdf.ImagePageSize
import com.angler.pdftool.databinding.ActivityImage2pdfBinding
import com.angler.pdftool.databinding.ItemImageBinding
import com.angler.pdftool.ui.reader.PdfReaderActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 功能区 3：图片转 PDF。
 *
 * 交互参考「页面组装 / 取页」（反馈 #8 / #9）：
 *  - 缩略图预览网格，勾选顺序 = 导出页序，序号显示在图片正中
 *  - 右上角 ✕ 单张移除；「全部移除」清空
 *  - 页面尺寸用 Chip 一行铺开，配文字说明当前模式
 */
class Image2PdfActivity : AppCompatActivity() {

    private lateinit var b: ActivityImage2pdfBinding
    private lateinit var fileAccess: FileAccess
    private lateinit var adapter: ImgAdapter

    private class Img(val uri: Uri, val file: File, val name: String) {
        val key: String get() = uri.toString()
    }

    private val images = mutableListOf<Img>()
    /** 已选图片下标，**有序** = 用户点击顺序 = 导出页序 */
    private val selected = linkedSetOf<Int>()
    private var sizeMode = ImagePageSize.NATIVE

    private val openImgs = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> if (uris.isNotEmpty()) loadImages(uris) }

    private val createDoc = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri -> if (uri != null) doExport(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityImage2pdfBinding.inflate(layoutInflater)
        setContentView(b.root)
        supportActionBar?.title = "图片转 PDF"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        fileAccess = FileAccess(this)
        adapter = ImgAdapter(
            onToggle = { pos -> toggle(pos) },
            onRemove = { pos -> removeImage(pos) },
        )
        b.rvImages.layoutManager = GridLayoutManager(this, 3)
        b.rvImages.adapter = adapter

        // 只用 image/*：带 */* 会把 PDF 也列出来，图片被排到后面很难选
        b.btnAdd.setOnClickListener { openImgs.launch(arrayOf("image/*")) }
        b.btnExport.setOnClickListener { startExport() }

        b.cgSize.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            sizeMode = when (id) {
                R.id.chipA4P -> ImagePageSize.A4_PORTRAIT
                R.id.chipA4L -> ImagePageSize.A4_LANDSCAPE
                R.id.chipUniformW -> ImagePageSize.UNIFORM_WIDTH
                R.id.chipUniformH -> ImagePageSize.UNIFORM_HEIGHT
                else -> ImagePageSize.NATIVE
            }
            refresh()
        }

        b.btnSelectAll.setOnClickListener {
            selected.clear()
            images.indices.forEach { selected.add(it) }
            refresh()
        }
        b.btnClearSel.setOnClickListener {
            selected.clear()
            refresh()
        }
        b.btnRemoveAll.setOnClickListener { confirmRemoveAll() }

        refresh()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    // ---------------------------------------------------------------- 加载

    private fun loadImages(uris: List<Uri>) {
        setBusy(true)
        lifecycleScope.launch {
            val added = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    if (images.any { it.key == uri.toString() }) return@mapNotNull null
                    runCatching {
                        val f = fileAccess.copyToCache(uri)
                        val probe = ImageDecoder.decode(f, maxEdgePx = 64, applyExif = false)
                        val bmp = probe.bitmap
                        bmp?.recycle()
                        if (bmp == null) return@runCatching null
                        Img(uri, f, fileAccess.queryMeta(uri)?.displayName ?: f.name)
                    }.getOrNull()
                }
            }
            val startIndex = images.size
            images += added
            added.indices.forEach { selected.add(startIndex + it) }
            setBusy(false)
            refresh()
            if (added.isEmpty()) toast("没有成功识别的图片")
        }
    }

    // ---------------------------------------------------------------- 选择 / 移除

    private fun toggle(pos: Int) {
        if (!selected.add(pos)) selected.remove(pos)
        refresh()
    }

    private fun removeImage(pos: Int) {
        if (pos !in images.indices) return
        val oldOrder = selected.toList()
        images.removeAt(pos)
        val newSel = linkedSetOf<Int>()
        oldOrder.forEach { old ->
            when {
                old < pos -> newSel.add(old)
                old > pos -> newSel.add(old - 1)
            }
        }
        selected.clear()
        selected.addAll(newSel)
        refresh()
        toast("已移除 1 张")
    }

    private fun confirmRemoveAll() {
        if (images.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("全部移除？")
            .setMessage("将清空列表里的 ${images.size} 张图片（不会删除手机里的原图）")
            .setPositiveButton("全部移除") { _, _ ->
                images.clear()
                selected.clear()
                refresh()
                toast("已清空列表")
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------------------------------------------------------------- 刷新

    private fun refresh() {
        adapter.submit(images, selected.toList())

        b.tvCount.text = "共 ${images.size} 张 · 已选 ${selected.size} 张"
        b.btnSelectAll.isEnabled = images.isNotEmpty() && selected.size < images.size
        b.btnClearSel.isEnabled = selected.isNotEmpty()
        b.btnRemoveAll.isEnabled = images.isNotEmpty()
        b.btnRemoveAll.alpha = if (images.isNotEmpty()) 1f else 0.4f
        b.btnExport.isEnabled = images.isNotEmpty() && selected.isNotEmpty()

        b.tvHint.text = when {
            images.isEmpty() -> "尚未添加图片"
            selected.isEmpty() -> "请点击图片选择要合成的页（按点击顺序导出）"
            else -> {
                val order = selected.take(8).joinToString(" → ") { "#${it + 1}" }
                val more = if (selected.size > 8) " …" else ""
                "导出页序：$order$more"
            }
        }

        b.tvSizeDesc.text = sizeDesc(sizeMode)
    }

    private fun sizeDesc(m: ImagePageSize): String = when (m) {
        ImagePageSize.NATIVE -> "每页尺寸 = 图片本身，不留白"
        ImagePageSize.A4_PORTRAIT -> "所有页统一 A4 竖版，等比缩放居中（有留白）"
        ImagePageSize.A4_LANDSCAPE -> "所有页统一 A4 横版，等比缩放居中（有留白）"
        ImagePageSize.UNIFORM_WIDTH -> "所有页等宽（取最宽图片），高度按比例，不留白"
        ImagePageSize.UNIFORM_HEIGHT -> "所有页等高（取最高图片），宽度按比例，不留白"
    }

    // ---------------------------------------------------------------- 导出

    private fun startExport() {
        if (images.isEmpty()) { toast("请先添加图片"); return }
        if (selected.isEmpty()) { toast("请至少选择一张图片"); return }
        val base = images.firstOrNull()?.name?.substringBeforeLast('.') ?: "images"
        createDoc.launch("${base}_合成.pdf")
    }

    /** 按勾选顺序取文件 —— 这就是自定义页序 */
    private fun selectedFiles(): List<File> =
        selected.mapNotNull { images.getOrNull(it)?.file }

    private fun doExport(targetUri: Uri) {
        val files = selectedFiles()
        val mode = sizeMode
        setBusy(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val work = File(fileAccess.cacheDir, "img2pdf_${System.currentTimeMillis()}.pdf")
                try {
                    val r = Image2PdfBuilder(fileAccess).build(files, mode, work)
                    if (r.ok) {
                        fileAccess.openOutput(targetUri).use { o ->
                            work.inputStream().use { i -> i.copyTo(o) }
                        }
                    }
                    r
                } finally {
                    runCatching { work.delete() }
                }
            }
            setBusy(false)
            val msg = buildString {
                if (result.ok) append("${result.pageCount} 页 · ${fmt(result.outputBytes)}")
                else append(result.message ?: "未知错误")
                if (result.failed.isNotEmpty()) {
                    append("\n\n跳过的文件：\n")
                    result.failed.take(6).forEach { append("· ").append(it).append('\n') }
                }
            }
            val dialog = AlertDialog.Builder(this@Image2PdfActivity)
                .setTitle(if (result.ok) "导出成功" else "导出失败")
                .setMessage(msg.trim())
            if (result.ok) {
                dialog.setPositiveButton("预览") { _, _ -> previewFile(targetUri) }
                dialog.setNeutralButton("所在目录") { _, _ -> openParentFolder(targetUri) }
                dialog.setNegativeButton(R.string.close, null)
            } else {
                dialog.setPositiveButton(R.string.ok, null)
            }
            dialog.show()
        }
    }

    // ---------------------------------------------------------------- 打开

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

    // ---------------------------------------------------------------- 工具

    private fun setBusy(busy: Boolean) {
        b.pbBusy.visibility = if (busy) View.VISIBLE else View.GONE
        b.btnAdd.isEnabled = !busy
        b.btnExport.isEnabled = !busy && selected.isNotEmpty()
        b.btnSelectAll.isEnabled = !busy && images.isNotEmpty() && selected.size < images.size
        b.btnClearSel.isEnabled = !busy && selected.isNotEmpty()
        b.btnRemoveAll.isEnabled = !busy && images.isNotEmpty()
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    private fun fmt(bytes: Long): String =
        if (bytes >= 1L shl 20) String.format("%.1f MB", bytes / 1048576.0)
        else String.format("%.0f KB", bytes / 1024.0)

    // ---------------------------------------------------------------- 适配器

    private class ImgAdapter(
        private val onToggle: (Int) -> Unit,
        private val onRemove: (Int) -> Unit,
    ) : RecyclerView.Adapter<ImgAdapter.VH>() {

        private val items = mutableListOf<Img>()
        private val selectedOrder = mutableListOf<Int>()
        private val thumbCache = object : android.util.LruCache<String, Bitmap>(48) {}

        fun submit(imgs: List<Img>, ordered: List<Int>) {
            items.clear(); items.addAll(imgs)
            selectedOrder.clear(); selectedOrder.addAll(ordered)
            notifyDataSetChanged()
        }

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemImageBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val img = items[position]
            val b = holder.binding
            // 左上：添加顺序（图片身份）
            b.tvBadge.text = "#${position + 1}"
            b.tvLabel.text = img.name

            val cached = thumbCache.get(img.key)
            if (cached != null) {
                b.ivThumb.setImageBitmap(cached)
            } else {
                b.ivThumb.setImageDrawable(null)
                val bmp = ImageDecoder.decode(img.file, maxEdgePx = 240, applyExif = false).bitmap
                if (bmp != null) {
                    thumbCache.put(img.key, bmp)
                    b.ivThumb.setImageBitmap(bmp)
                }
            }

            val order = selectedOrder.indexOf(position)
            val isSel = order >= 0
            // 未选中变暗；不加绿色蒙层（照片染色难看）
            b.root.alpha = if (isSel) 1f else 0.4f

            // 正中：导出页序（大号圆标）
            if (isSel) {
                b.tvOrder.visibility = View.VISIBLE
                b.tvOrder.text = (order + 1).toString()
            } else {
                b.tvOrder.visibility = View.GONE
            }

            b.root.setOnClickListener { onToggle(position) }
            b.btnRemove.setOnClickListener { onRemove(position) }
        }

        class VH(val binding: ItemImageBinding) : RecyclerView.ViewHolder(binding.root)
    }
}