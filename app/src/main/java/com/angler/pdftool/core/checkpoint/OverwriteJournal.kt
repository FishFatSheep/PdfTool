package com.angler.pdftool.core.checkpoint

import android.content.Context
import android.net.Uri
import android.util.Log
import com.tom_roush.pdfbox.pdmodel.PDDocument
import org.json.JSONObject
import java.io.File

/**
 * 「覆盖原文件」的操作日志（journal）—— 覆盖中断的崩溃恢复。
 *
 * ## 为什么需要
 * 覆盖流程是：备份 → `openOutputStream("wt")` 截断写入 → 回读校验。
 * 第 3 步执行到一半被系统杀死 / 断电，原文件已被截断但没写完 → **文件损坏**。
 * 备份是有的，但没有 journal，App 下次启动根本不知道「上次有文件正在被覆盖」，
 * 于是永远不会去恢复 → 用户的原文件就废了。
 *
 * ## 关键设计：不能看到 journal 就盲目回滚
 * 「写入成功但还没删 journal」也会留下残余。如果这时直接拿旧备份覆盖回去，
 * 反而把用户的新数据冲掉。所以恢复前**必须先校验当前文件是否还能正常打开**：
 *
 * ```
 * 有残留 journal
 *   ├─ 备份不存在        → 删 journal，报错
 *   ├─ 当前文件可正常打开 → 只删 journal（写入其实成功了）
 *   └─ 当前文件打不开     → 从备份恢复 ✅
 * ```
 */
object OverwriteJournal {

    private const val TAG = "OverwriteJournal"
    private const val FILE_NAME = "overwrite.journal"

    private fun journalFile(context: Context) = File(context.cacheDir, FILE_NAME)

    /**
     * 覆盖开始前调用（在动原文件**之前**）。
     * 用 tmp + rename 原子写，避免 journal 自己写一半。
     */
    fun begin(context: Context, targetUri: Uri, backup: File, expectedPages: Int = -1) {
        runCatching {
            val json = JSONObject().apply {
                put("version", 1)
                put("targetUri", targetUri.toString())
                put("backupPath", backup.absolutePath)
                put("expectedPages", expectedPages)
                put("startedAt", System.currentTimeMillis())
            }
            val f = journalFile(context)
            val tmp = File(f.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(json.toString())
            if (f.exists() && !f.delete()) Log.w(TAG, "旧 journal 删除失败")
            if (!tmp.renameTo(f)) {
                // rename 失败就退化为直接写（仍比没有强）
                f.writeText(json.toString())
                tmp.delete()
            }
            Log.i(TAG, "journal begin → ${targetUri}")
        }.onFailure { Log.w(TAG, "写 journal 失败: ${it.message}") }
    }

    /** 覆盖成功且校验通过后调用 */
    fun commit(context: Context) {
        runCatching { journalFile(context).delete() }
        Log.i(TAG, "journal commit")
    }

    /** 是否还有未完成的覆盖（UI 可用来判断） */
    fun hasPending(context: Context): Boolean = journalFile(context).exists()

    /**
     * 启动时调用：处理残留 journal。
     * @return 给用户看的提示；null 表示没有需要处理的
     */
    fun recoverIfNeeded(context: Context): String? {
        val f = journalFile(context)
        if (!f.exists()) return null

        val entry = runCatching {
            val json = JSONObject(f.readText())
            Entry(
                uri = json.getString("targetUri"),
                backupPath = json.getString("backupPath"),
                expectedPages = json.optInt("expectedPages", -1),
            )
        }.getOrNull()

        if (entry == null) {
            runCatching { f.delete() }
            Log.w(TAG, "journal 内容损坏，已丢弃")
            return "上次覆盖的记录已损坏，无法判断是否成功。请检查原文件是否正常。"
        }

        val backup = File(entry.backupPath)
        if (!backup.exists() || backup.length() == 0L) {
            runCatching { f.delete() }
            Log.w(TAG, "备份缺失: ${entry.backupPath}")
            return "检测到上次覆盖未完成，但备份文件已丢失，无法自动恢复。"
        }

        val uri = Uri.parse(entry.uri)

        // 关键：先判断当前文件是否完好
        val currentPages = tryOpenPages(context, uri)
        if (currentPages != null) {
            // 能正常打开 → 写入其实成功了（或原文件根本没被改），只清 journal，不回滚
            runCatching { f.delete() }
            runCatching { backup.delete() }
            Log.i(TAG, "当前文件完好（$currentPages 页），仅清理 journal，不回滚")
            return "上次覆盖已成功完成（${currentPages} 页），已清理记录。"
        }

        // 确实损坏 → 从备份恢复
        return try {
            context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                backup.inputStream().use { input -> input.copyTo(out) }
            } ?: error("无法打开目标文件写入")

            val okPages = tryOpenPages(context, uri)
            if (okPages == null) {
                return "尝试恢复失败：写入后仍无法打开。备份保留在 ${entry.backupPath}"
            }
            runCatching { f.delete() }
            runCatching { backup.delete() }
            Log.i(TAG, "已从备份恢复: $uri（$okPages 页）")
            "检测到上次覆盖被中断，原文件已损坏，**已自动从备份恢复**（$okPages 页）。"
        } catch (e: Throwable) {
            Log.w(TAG, "恢复失败: ${e.message}")
            "上次覆盖中断，自动恢复失败：${e.message}\n备份仍在：${entry.backupPath}"
        }
    }

    /** 能打开就返回页数，打不开返回 null */
    private fun tryOpenPages(context: Context, uri: Uri): Int? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            PDDocument.load(input).use { it.numberOfPages }
        }
    }.getOrNull()

    /** 清理缓存时一起清掉的历史备份 */
    fun clearAllBackups(context: Context) {
        // 必须与 FileAccess.backupDir 保持一致（overwrite_backup）
        runCatching { File(context.cacheDir, "overwrite_backup").deleteRecursively() }
    }

    private data class Entry(val uri: String, val backupPath: String, val expectedPages: Int)
}