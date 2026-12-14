package com.angler.pdftool.core.io

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException

/**
 * SAF 文件访问封装。
 *
 * 关键点（设计文档 10.2）：
 *  - PdfRenderer 需要 ParcelFileDescriptor（可 seek），PDFBox 需要 File（随机访问）
 *  - content:// 不一定支持 seek，所以统一复制到 app 缓存后再交给 PDF 引擎
 */
class FileAccess(private val context: Context) {

    /** 供自检等需要 Context 的场景使用（如 FileProvider 取 URI） */
    val appContext: Context get() = context

    private val cr get() = context.contentResolver

    /** app 缓存根目录 */
    val cacheDir: File
        get() = context.cacheDir

    // ---------------------------------------------------------------- 目录

    /** PDFBox 磁盘溢出临时目录 */
    val scratchDir: File
        get() = File(context.cacheDir, "pdfscratch").apply { mkdirs() }

    /** 检查点目录（断点续传） */
    val checkpointDir: File
        get() = File(context.cacheDir, "checkpoints").apply { mkdirs() }

    /** 源文件缓存目录 */
    val sourceCacheDir: File
        get() = File(context.cacheDir, "sources").apply { mkdirs() }

    /** 覆盖备份目录 */
    val backupDir: File
        get() = File(context.cacheDir, "overwrite_backup").apply { mkdirs() }

    // ---------------------------------------------------------------- 元信息

    data class FileMeta(val displayName: String, val size: Long)

    fun queryMeta(uri: Uri): FileMeta? {
        return runCatching {
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { c ->
                    if (!c.moveToFirst()) return@use null
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    val name = if (nameIdx >= 0) c.getString(nameIdx) else null
                    val size = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else -1L
                    FileMeta(name ?: "unnamed.pdf", size)
                }
        }.getOrNull()
    }

    // ---------------------------------------------------------------- 读写

    /**
     * 复制 content:// 到本地缓存，返回可随机访问的 File。
     * 同一 URI 会复用已有缓存（按 uri + size 判断）。
     */
    fun copyToCache(uri: Uri): File {
        val meta = queryMeta(uri)
        val safeName = (meta?.displayName ?: "doc.pdf").replace(Regex("[^\\w.\\-\\u4e00-\\u9fa5]"), "_")
        val key = uri.toString().hashCode().toUInt().toString(16)
        val target = File(sourceCacheDir, "${key}_$safeName")

        if (target.exists() && meta != null && meta.size > 0 && target.length() == meta.size) {
            return target   // 缓存命中
        }

        cr.openInputStream(uri)?.use { input ->
            target.outputStream().use { output -> input.copyTo(output, DEFAULT_BUFFER) }
        } ?: throw IOException("无法打开输入流: $uri")

        return target
    }

    fun openOutput(uri: Uri): java.io.OutputStream =
        cr.openOutputStream(uri, "wt") ?: throw IOException("无法打开输出流: $uri")

    // ---------------------------------------------------------------- 写权限探测

    /**
     * 判断 URI 是否可写。
     *
     * ⚠️ 绝对不能用 openOutputStream 探测 —— 那会直接把文件截断！
     * 必须查 DocumentsContract 的 FLAG_SUPPORTS_WRITE 位（设计文档 4.2.2）。
     */
    fun canWrite(uri: Uri): Boolean {
        if (uri.scheme != "content") return false
        return runCatching {
            cr.query(uri, arrayOf(DocumentsContract.Document.COLUMN_FLAGS), null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use false
                val idx = c.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
                if (idx < 0) return@use false
                val flags = c.getInt(idx)
                (flags and DocumentsContract.Document.FLAG_SUPPORTS_WRITE) != 0
            } ?: false
        }.getOrDefault(false)
    }

    // ---------------------------------------------------------------- 磁盘

    /** 缓存目录可用空间（字节） */
    fun availableCacheBytes(): Long = runCatching {
        StatFs(context.cacheDir.absolutePath).availableBytes
    }.getOrDefault(0L)

    /**
     * 磁盘空间预检：处理需要约 「输出大小 × 2.2」 的空间（设计文档 4.5.5）。
     */
    fun hasSpaceFor(estimatedOutputBytes: Long): Boolean =
        availableCacheBytes() >= (estimatedOutputBytes * 22 / 10)

    // ---------------------------------------------------------------- 清理

    fun clearScratch() = scratchDir.deleteRecursively().also { scratchDir.mkdirs() }

    fun clearCheckpoints() = checkpointDir.deleteRecursively().also { checkpointDir.mkdirs() }

    fun clearAllCaches() {
        clearScratch()
        clearCheckpoints()
        sourceCacheDir.deleteRecursively()
        backupDir.deleteRecursively()
    }

    /** 缓存目录当前占用 */
    fun cacheUsageBytes(): Long = runCatching {
        context.cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }.getOrDefault(0L)

    companion object {
        private const val DEFAULT_BUFFER = 64 * 1024
    }
}