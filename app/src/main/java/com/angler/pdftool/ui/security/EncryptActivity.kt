package com.angler.pdftool.ui.security

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.angler.pdftool.R
import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.core.pdf.MemoryProfile
import com.angler.pdftool.core.security.PdfSecurity
import com.angler.pdftool.core.settings.SettingsStore
import com.angler.pdftool.databinding.ActivityEncryptBinding
import com.angler.pdftool.ui.reader.PdfReaderActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 加密 PDF：设置密码与操作限制，另存为新文件。
 */
class EncryptActivity : AppCompatActivity() {

    private lateinit var b: ActivityEncryptBinding
    private lateinit var fileAccess: FileAccess

    private var sourceFile: File? = null
    private var sourceUri: Uri? = null
    private var sourceName: String = "文件"
    private var pendingParams: Params? = null

    private data class Params(
        val openPwd: String,
        val ownerPwd: String,
        val allowed: Set<PdfSecurity.Allow>,
        val keyLength: Int,
    )

    private val pickPdf = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) onPicked(uri) }

    private val createDoc = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri ->
        val p = pendingParams
        if (uri != null && p != null) encryptTo(uri, p)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityEncryptBinding.inflate(layoutInflater)
        setContentView(b.root)
        supportActionBar?.title = "加密 PDF"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        fileAccess = FileAccess(this)

        b.btnPick.setOnClickListener { pickPdf.launch(arrayOf("application/pdf", "*/*")) }
        b.btnGo.setOnClickListener { startEncrypt() }

        pickPdf.launch(arrayOf("application/pdf", "*/*"))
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

                    // 预检：已被打开密码保护的文件无法直接再加密
                    lifecycleScope.launch {
                        val state = withContext(Dispatchers.IO) {
                            com.angler.pdftool.core.pdf.PdfOpen.probe(file)
                        }
                        if (state == com.angler.pdftool.core.pdf.PdfOpen.LockState.NEED_PASSWORD) {
                            b.btnGo.isEnabled = false
                            b.tvFileMeta.text = "已加密：需要先解密才能改密码"
                            com.angler.pdftool.ui.common.PdfPasswordDialogs.showNeedPassword(
                                this@EncryptActivity, name, uri,
                            )
                        } else if (state == com.angler.pdftool.core.pdf.PdfOpen.LockState.BROKEN) {
                            b.btnGo.isEnabled = false
                            b.tvFileMeta.text = "文件可能已损坏"
                        }
                    }
                },
                onFailure = { e ->
                    b.tvFileName.text = "读取失败"
                    b.tvFileMeta.text = e.message
                    toast("无法读取文件：${e.message}")
                }
            )
        }
    }

    // ---------------------------------------------------------------- 加密

    private fun startEncrypt() {
        val file = sourceFile ?: return toast("请先选择 PDF")

        val openPwd = b.etOpenPwd.text?.toString() ?: ""
        val ownerPwd = b.etOwnerPwd.text?.toString() ?: ""

        if (ownerPwd.isEmpty()) {
            b.tilOwnerPwd.error = "权限密码不能为空"
            b.tilOwnerPwd.requestFocus()
            return
        }
        b.tilOwnerPwd.error = null

        if (openPwd.isNotEmpty() && openPwd == ownerPwd) {
            simpleDialog("密码过于简单", "打开密码与权限密码相同，建议设置为不同的密码。")
            return
        }

        val allowed = buildSet {
            if (b.cbPrint.isChecked) add(PdfSecurity.Allow.PRINT)
            if (b.cbCopy.isChecked) add(PdfSecurity.Allow.COPY)
            if (b.cbModify.isChecked) add(PdfSecurity.Allow.MODIFY)
            if (b.cbAnnotate.isChecked) add(PdfSecurity.Allow.ANNOTATE)
        }
        val keyLength = if (b.rbAes256.isChecked) 256 else 128

        val summary = buildString {
            append("文件：").append(sourceName).append("\n\n")
            append("打开密码：").append(if (openPwd.isEmpty()) "不设置（任何人可打开）" else "已设置").append('\n')
            append("权限密码：已设置\n\n")
            if (allowed.size == PdfSecurity.Allow.entries.size) {
                append("操作限制：无（全部允许）\n")
            } else {
                append("禁止的操作：\n")
                PdfSecurity.Allow.entries.filter { it !in allowed }.forEach {
                    append("  🚫 ").append(it.label.removePrefix("允许")).append('\n')
                }
            }
            append("\n加密强度：AES-").append(keyLength)
            if (openPwd.isEmpty()) {
                append("\n\n⚠ 未设置打开密码：别人仍可打开（但受操作限制）。")
            }
        }

        AlertDialog.Builder(this)
            .setTitle("确认加密")
            .setMessage(summary)
            .setPositiveButton("加密") { _, _ ->
                pendingParams = Params(openPwd, ownerPwd, allowed, keyLength)
                val base = sourceName.removeSuffix(".pdf").removeSuffix(".PDF").ifBlank { "文件" }
                createDoc.launch("${base}_已加密.pdf")
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun encryptTo(targetUri: Uri, p: Params) {
        val src = sourceFile ?: return toast("源文件丢失")
        b.btnGo.isEnabled = false
        b.btnGo.text = "正在加密…"

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val work = File(fileAccess.cacheDir, "enc_${System.currentTimeMillis()}.pdf")
                try {
                    val r = PdfSecurity.encrypt(
                        source = src,
                        output = work,
                        ownerPassword = p.ownerPwd,
                        userPassword = p.openPwd,
                        allowed = p.allowed,
                        keyLength = p.keyLength,
                        memory = memory(),
                    )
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
            b.btnGo.text = "开始加密"
            if (result.ok) {
                showSuccess(targetUri, p)
            } else {
                simpleDialog("加密失败", result.message ?: "未知错误")
            }
        }
    }

    private fun showSuccess(targetUri: Uri, p: Params) {
        val msg = buildString {
            append("已生成加密副本：\n")
            append(sourceName.removeSuffix(".pdf")).append("_已加密.pdf\n\n")
            append("加密强度：AES-").append(p.keyLength).append('\n')
            if (p.openPwd.isNotEmpty()) {
                append("打开该 PDF 需要输入你设置的打开密码。")
            } else {
                append("未设置打开密码，任何人都能打开，但会受操作限制。")
            }
        }
        AlertDialog.Builder(this)
            .setTitle("加密成功")
            .setMessage(msg)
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

    private fun simpleDialog(title: String, message: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}