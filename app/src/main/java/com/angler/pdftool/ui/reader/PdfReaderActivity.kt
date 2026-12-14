package com.angler.pdftool.ui.reader

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.angler.pdftool.R
import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.ui.common.PdfPasswordDialogs
import com.angler.pdftool.core.pdf.PdfOpen
import com.angler.pdftool.core.pdf.PdfError
import com.angler.pdftool.core.pdf.PdfPageRenderer
import com.angler.pdftool.databinding.ActivityPdfReaderBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 简易 PDF 阅读器（反馈 #3）。
 *
 * 入口：
 *  A. 导出成功后「预览」
 *  B. 页面组装里预览源文件
 *  C. 首页「PDF 阅读」
 *  D. 外部 App 用 ACTION_VIEW 打开
 *
 * 能力：横向滑动翻页、双指缩放、双击放大、跳页。
 * 不做：文本搜索、目录、书签、记住阅读位置（按用户要求）。
 */
class PdfReaderActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URI = "extra_uri"
        const val EXTRA_TITLE = "extra_title"

        /** 缓存页数上限（含当前页） */
        private const val CACHE_LIMIT = 3
    }

    private lateinit var b: ActivityPdfReaderBinding
    private lateinit var fileAccess: FileAccess

    private var renderer: PdfPageRenderer? = null
    private var pageCount = 0
    private var current = 0
    private var loadingJob: kotlinx.coroutines.Job? = null

    /** 页号 → 位图（最多 CACHE_LIMIT 张） */
    private val cache = LinkedHashMap<Int, Bitmap>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityPdfReaderBinding.inflate(layoutInflater)
        setContentView(b.root)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        // 阅读时不自动锁屏
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        fileAccess = FileAccess(this)

        val uriStr = intent.getStringExtra(EXTRA_URI)
            ?: intent?.data?.toString()
        if (uriStr == null) {
            toast("没有指定文件")
            finish()
            return
        }
        val uri = Uri.parse(uriStr)
        supportActionBar?.title = intent.getStringExtra(EXTRA_TITLE) ?: "PDF 预览"

        b.pageView.onSwipeLeft = { goTo(current + 1) }
        b.pageView.onSwipeRight = { goTo(current - 1) }
        b.pageView.onSingleTap = { toggleBars() }
        b.btnPrev.setOnClickListener { goTo(current - 1) }
        b.btnNext.setOnClickListener { goTo(current + 1) }
        b.btnJump.setOnClickListener { showJumpDialog() }

        openDocument(uri)
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onDestroy() {
        loadingJob?.cancel()
        renderer?.close()
        renderer = null
        cache.values.forEach { runCatching { it.recycle() } }
        cache.clear()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 打开

    private fun openDocument(uri: Uri) {
        setLoading(true, "正在打开…")
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) {
                runCatching { fileAccess.copyToCache(uri) }.getOrNull()
            }
            val name = runCatching { fileAccess.queryMeta(uri)?.displayName }.getOrNull() ?: "这个 PDF"
            if (file == null) {
                setLoading(false)
                b.tvEmpty.visibility = View.VISIBLE
                b.tvEmpty.text = "打开失败：\n无法读取文件"
                b.bottomBar.visibility = View.GONE
                return@launch
            }

            // 先统一预检：加密文件用对话框引导去解密
            when (withContext(Dispatchers.IO) { PdfOpen.probe(file) }) {
                PdfOpen.LockState.NEED_PASSWORD -> {
                    setLoading(false)
                    b.tvEmpty.visibility = View.VISIBLE
                    b.tvEmpty.text = "打开失败：\n需要密码"
                    b.bottomBar.visibility = View.GONE
                    PdfPasswordDialogs.showNeedPassword(this@PdfReaderActivity, name, uri)
                    return@launch
                }
                PdfOpen.LockState.BROKEN -> {
                    setLoading(false)
                    b.tvEmpty.visibility = View.VISIBLE
                    b.tvEmpty.text = "打开失败：\n${PdfError.MSG_BROKEN}"
                    b.bottomBar.visibility = View.GONE
                    return@launch
                }
                PdfOpen.LockState.OK -> Unit
            }

            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val r = PdfPageRenderer(file)
                    val count = r.pageCount
                    if (count <= 0) {
                        r.close()
                        error("这份 PDF 没有可显示的页面")
                    }
                    r to count
                }
            }
            setLoading(false)
            result.fold(
                onSuccess = { (r, count) ->
                    renderer = r
                    pageCount = count
                    b.tvEmpty.visibility = View.GONE
                    goTo(0)
                },
                onFailure = { e ->
                    b.tvEmpty.visibility = View.VISIBLE
                    b.tvEmpty.text = "打开失败：\n${PdfError.userMessage(e)}"
                    b.bottomBar.visibility = View.GONE
                }
            )
        }
    }

    // ---------------------------------------------------------------- 渲染

    private fun goTo(index: Int) {
        if (pageCount <= 0) return
        val target = index.coerceIn(0, pageCount - 1)
        if (target == current && cache.containsKey(target)) {
            updateUi()
            return
        }
        current = target
        updateUi()

        val cached = cache[target]
        if (cached != null) {
            b.pageView.setPageBitmap(cached)
            setLoading(false)
            prefetchNeighbors()
            return
        }

        setLoading(true)
        loadingJob?.cancel()
        loadingJob = lifecycleScope.launch {
            val w = b.pageView.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            val h = b.pageView.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
            val bmp = withContext(Dispatchers.IO) {
                renderer?.render(target, w, h)
            }
            if (isFinishing || isDestroyed) return@launch
            setLoading(false)
            if (bmp == null) {
                toast("第 ${target + 1} 页渲染失败")
                return@launch
            }
            // 渲染结果到达时用户可能已经翻走了
            if (current != target) return@launch
            putCache(target, bmp)
            b.pageView.setPageBitmap(bmp)
            prefetchNeighbors()
        }
    }

    private fun prefetchNeighbors() {
        // 只预热相邻页，避免内存峰值
        lifecycleScope.launch(Dispatchers.IO) {
            for (i in intArrayOf(current + 1, current - 1)) {
                if (i < 0 || i >= pageCount) continue
                if (cache.containsKey(i)) continue
                val w = b.pageView.width.takeIf { it > 0 } ?: return@launch
                val h = b.pageView.height.takeIf { it > 0 } ?: return@launch
                val bmp = renderer?.render(i, w, h) ?: continue
                withContext(Dispatchers.Main) { putCache(i, bmp) }
            }
        }
    }

    private fun putCache(page: Int, bmp: Bitmap) {
        cache[page] = bmp
        while (cache.size > CACHE_LIMIT) {
            val oldest = cache.keys.first()
            if (oldest == current) break
            val removed = cache.remove(oldest)
            removed?.let { runCatching { it.recycle() } }
        }
    }

    // ---------------------------------------------------------------- UI

    private fun updateUi() {
        b.tvPage.text = "${current + 1} / $pageCount"
        b.btnPrev.isEnabled = current > 0
        b.btnNext.isEnabled = current < pageCount - 1
    }

    private fun setLoading(show: Boolean, text: String? = null) {
        b.pbLoading.visibility = if (show) View.VISIBLE else View.GONE
        if (text != null) {
            b.tvEmpty.visibility = View.VISIBLE
            b.tvEmpty.text = text
        } else if (!show) {
            b.tvEmpty.visibility = View.GONE
        }
    }

    private fun toggleBars() {
        val visible = b.bottomBar.visibility == View.VISIBLE
        b.bottomBar.visibility = if (visible) View.GONE else View.VISIBLE
        supportActionBar?.let { if (visible) it.hide() else it.show() }
    }

    private fun showJumpDialog() {
        if (pageCount <= 0) return
        val input = EditText(this).apply {
            hint = "1 – $pageCount"
            setText((current + 1).toString())
            setSelection(text.length)
        }
        val wrap = FrameLayout(this).apply {
            setPadding(56, 24, 56, 8)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("跳到第几页")
            .setView(wrap)
            .setPositiveButton(R.string.ok) { _, _ ->
                val n = input.text.toString().trim().toIntOrNull()
                if (n == null || n < 1 || n > pageCount) {
                    toast("请输入 1 – $pageCount 之间的页号")
                } else {
                    goTo(n - 1)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}