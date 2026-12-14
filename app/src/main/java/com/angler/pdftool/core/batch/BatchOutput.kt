package com.angler.pdftool.core.batch

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.File

/**
 * 批量输出目录（SAF tree）。
 *
 * 所有输出写进用户选定的一个目录；重名由调用方用 [BatchNaming.unique] 处理。
 */
class BatchOutput(context: Context, private val treeUri: Uri) {

    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val root: DocumentFile? = DocumentFile.fromTreeUri(appContext, treeUri)

    val displayName: String
        get() = root?.name ?: "已选目录"

    val valid: Boolean get() = root?.canWrite() == true

    /** 目录里已存在的文件名（用于去重） */
    fun existingNames(): Set<String> = runCatching {
        root?.listFiles()?.mapNotNull { it.name }?.toSet() ?: emptySet()
    }.getOrDefault(emptySet())

    /** 新建 PDF 文件，返回可写 URI；失败返回 null */
    fun createFile(name: String): Uri? = runCatching {
        root?.createFile("application/pdf", name)?.uri
    }.getOrNull()

    /** 把临时文件写进目标 URI */
    fun write(targetUri: Uri, work: File) {
        resolver.openOutputStream(targetUri)?.use { o ->
            work.inputStream().use { i -> i.copyTo(o) }
        } ?: error("无法写入输出目录")
    }

    /** 删除写了一半的目标（失败清理） */
    fun deleteIfExists(targetUri: Uri) {
        runCatching { DocumentFile.fromSingleUri(appContext, targetUri)?.delete() }
    }

    /** 尝试打开输出目录 */
    fun openInFileManager(): Boolean = runCatching {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(treeUri, "resource/folder")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        appContext.startActivity(intent)
        true
    }.getOrDefault(false)
}