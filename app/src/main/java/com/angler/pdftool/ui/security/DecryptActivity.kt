package com.angler.pdftool.ui.security

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.angler.pdftool.R
import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.core.pdf.MemoryProfile
import com.angler.pdftool.core.pdf.PdfOpen
import com.angler.pdftool.core.security.PdfSecurity
import com.angler.pdftool.core.settings.SettingsStore
import com.angler.pdftool.databinding.ActivityDecryptBinding
import com.angler.pdftool.ui.reader.PdfReaderActivity
import com.google.android.material.textfield.TextInputEditText
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 解密 PDF：移除密码保护，生成无保护副本。
 *
 * - 需要用户密码时：弹窗输入，**不限次数**
 * - 仅权限密码时：先列出被限制的操作，用户确认后再解密
 */
class DecryptActivity : AppCompatActivity() {

    private lateinit var b: ActivityDecryptBinding
    private lateinit var fileAccess: FileAccess

    private var sourceFile: File? = null
    private var sourceUri: Uri? = null
    private var sourceName: String = "文件"
    private var pendingPassword: String? = null

    private val pickPdf = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) onPicked(uri) }

    private val createDoc = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri ->
        val pwd = pendingPassword
        if (uri != null && pwd != null) decryptTo(uri, pwd)
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityDecryptBinding.inflate(layoutInflater)
        setContentView(b.root)
        supportActionBar?.title = "解密 PDF"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        fileAccess = FileAccess(this)

        b.btnPick.setOnClickListener { pickPdf.launch(arrayOf("application/pdf", "*/*")) }
        b.btnGo.setOnClickListener { startDecryptFlow() }

        // 被其它功能「去解密」跳转过来时，直接带上文件
        val incoming = intent.getStringExtra(EXTRA_URI)
        if (incoming != null) {
            runCatching { onPicked(Uri.parse(incoming)) }
        } else {
            pickPdf.launch(arrayOf("application/pdf", "*/*"))
        }
    }

    companion object {
        /** 由其它页面「去解密」跳转时携带的源文件 URI */
        const val EXTRA_URI = "extra_uri"
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    // ---------------------------------------------------------------- 选文件

    private fun onPicked(uri: Uri) {
        b.tvFileName.text = "正在读取…"
        b.tvFileMeta.text = ""
        b.btnGo.isEnabled = false

        lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) {
                runCatching {
                    val file = fileAccess.copyToCache(uri)
                    val meta = fileAccess.queryMeta(uri)
                    Triple(file, meta?.displayName ?: file.name, file.length())
                }
            }
            info.fold(
                onSuccess = { (file, name, size) ->
                    sourceFile = file
                    sourceUri = uri
                    sourceName = name
                    b.tvFileName.text = name
                    b.tvFileMeta.text = formatSize(size)
                    b.btnGo.isEnabled = true
                },
                onFailure = { e ->
                    b.tvFileName.text = "读取失败"
                    b.tvFileMeta.text = e.message
                    toast("无法读取文件：${e.message}")
                }
            )
        }
    }

    // ---------------------------------------------------------------- 主流程

    private fun startDecryptFlow() {
        val file = sourceFile ?: return toast("请先选择 PDF")
        b.btnGo.isEnabled = false
        b.tvFileMeta.text = "正在检测加密状态…"

        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { PdfSecurity.inspect(file, memory()) }
            b.btnGo.isEnabled = true
            when (r) {
                is PdfSecurity.Inspect.NotEncrypted -> {
                    b.tvFileMeta.text = ""
                    simpleDialog("无需解密", "这个 PDF 没有密码保护，可以直接使用。")
                }
                is PdfSecurity.Inspect.NeedPassword -> {
                    b.tvFileMeta.text = "已加密，需要密码"
                    askPassword()
                }
                is PdfSecurity.Inspect.FullAccess -> {
                    b.tvFileMeta.text = "已加密，但拥有完整权限"
                    confirmDialog("此文件已加密", "已检测到它带有密码保护，但没有限制任何操作。\n\n是否生成一个无需密码的副本？", "")
                        .setPositiveButton("解密") { _, _ -> beginSave("") }
                        .show()
                }
                is PdfSecurity.Inspect.Restricted -> {
                    b.tvFileMeta.text = "已加密，有 ${r.limits.size} 项限制"
                    showRestrictions(r.limits) { beginSave("") }
                }
                is PdfSecurity.Inspect.Failure -> {
                    b.tvFileMeta.text = ""
                    simpleDialog("无法读取", r.message)
                }
            }
        }
    }

    /** 密码弹窗：**不限次数**，错了可以一直重试 */
    private fun askPassword() {
        val v = layoutInflater.inflate(R.layout.dialog_password, null)
        val et = v.findViewById<TextInputEditText>(R.id.etPassword)
        val tvErr = v.findViewById<android.widget.TextView>(R.id.tvError)
        v.findViewById<android.widget.TextView>(R.id.tvFileName).text = sourceName

        val dialog = AlertDialog.Builder(this)
            .setTitle("此 PDF 需要密码")
            .setView(v)
            .setPositiveButton("解密", null)
            .setNegativeButton(R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            val okBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            fun submit() {
                val pwd = et.text?.toString() ?: ""
                if (pwd.isEmpty()) {
                    tvErr.text = "请输入密码"
                    tvErr.visibility = android.view.View.VISIBLE
                    return
                }
                okBtn.isEnabled = false
                tvErr.visibility = android.view.View.GONE
                lifecycleScope.launch {
                    val r = withContext(Dispatchers.IO) {
                        PdfSecurity.inspectWithPassword(sourceFile!!, pwd, memory())
                    }
                    okBtn.isEnabled = true
                    when (r) {
                        is PdfSecurity.Inspect.NeedPassword -> {
                            // 不限制次数：清空输入，继续重试
                            tvErr.text = "密码错误，请重试"
                            tvErr.visibility = android.view.View.VISIBLE
                            et.setText("")
                            et.requestFocus()
                        }
                        is PdfSecurity.Inspect.Failure -> {
                            tvErr.text = r.message
                            tvErr.visibility = android.view.View.VISIBLE
                        }
                        is PdfSecurity.Inspect.Restricted -> {
                            dialog.dismiss()
                            showRestrictions(r.limits) { beginSave(pwd) }
                        }
                        is PdfSecurity.Inspect.FullAccess -> {
                            dialog.dismiss()
                            beginSave(pwd)
                        }
                        is PdfSecurity.Inspect.NotEncrypted -> {
                            dialog.dismiss()
                            simpleDialog("无需解密", "这个 PDF 没有密码保护。")
                        }
                    }
                }
            }
            okBtn.setOnClickListener { submit() }
            et.setOnEditorActionListener { _, _, _ -> submit(); true }
        }
        dialog.show()
    }

    /** 权限限制提示：只列被限制的项 */
    private fun showRestrictions(limits: List<PdfSecurity.Limit>, onConfirm: () -> Unit) {
        val msg = buildString {
            append(sourceName).append("\n\n")
            if (limits.isEmpty()) {
                append("此文件已加密，但没有检测到操作限制。")
            } else {
                append("无需密码即可打开，但限制了以下操作：\n\n")
                limits.forEach { append("🚫  ").append(it.label).append('\n') }
                append("\n解密后将移除全部 ").append(limits.size).append(" 项限制，生成一个无保护的副本。")
            }
        }
        AlertDialog.Builder(this)
            .setTitle(if (limits.isEmpty()) "此文件已加密" else "此文件有权限限制")
            .setMessage(msg)
            .setPositiveButton("解密") { _, _ -> onConfirm() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------------------------------------------------------------- 保存

    private fun beginSave(password: String) {
        pendingPassword = password
        val base = sourceName.removeSuffix(".pdf").removeSuffix(".PDF").ifBlank { "文件" }
        createDoc.launch("${base}_已解密.pdf")
    }

    private fun decryptTo(targetUri: Uri, password: String) {
        val src = sourceFile ?: return toast("源文件丢失")
        b.btnGo.isEnabled = false
        b.tvFileMeta.text = "正在解密…"

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val work = File(fileAccess.cacheDir, "dec_${System.currentTimeMillis()}.pdf")
                try {
                    val r = PdfSecurity.decrypt(src, password, work, memory())
                    if (!r.ok) return@withContext r
                    fileAccess.openOutput(targetUri).use { o ->
                        work.inputStream().use { i -> i.copyTo(o) }
                    }
                    PdfSecurity.Result(true)
                } catch (e: Throwable) {
                    PdfSecurity.Result(false, e.message ?: "写入失败")
                } finally {
                    runCatching { work.delete() }
                }
            }
            b.btnGo.isEnabled = true
            b.tvFileMeta.text = ""
            if (result.ok) {
                showSuccess(targetUri)
            } else {
                simpleDialog("解密失败", result.message ?: "未知错误")
            }
        }
    }

    private fun showSuccess(targetUri: Uri) {
        AlertDialog.Builder(this)
            .setTitle("解密成功")
            .setMessage("已生成无密码保护的副本：\n${sourceName.removeSuffix(".pdf")}_已解密.pdf")
            .setPositiveButton("预览") { _, _ ->
                startActivity(
                    Intent(this, PdfReaderActivity::class.java)
                        .putExtra(PdfReaderActivity.EXTRA_URI, targetUri.toString())
                )
            }
            .setNeutralButton("所在目录") { _, _ -> openParentFolder(targetUri) }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    // ---------------------------------------------------------------- 工具

    private fun memory() = MemoryProfile.pick(
        totalBytes = sourceFile?.length() ?: 0L,
        scratchDir = fileAccess.scratchDir,
        mode = SettingsStore.memoryMode,
        scratchLimit = SettingsStore.scratchLimit,
    )

    private fun confirmDialog(title: String, message: String, positive: String) =
        AlertDialog.Builder(this).setTitle(title).setMessage(message)

    private fun simpleDialog(title: String, message: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.ok, null)
            .show()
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

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}