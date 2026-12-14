package com.angler.pdftool.ui.watermark

import android.app.Activity
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.angler.pdftool.R
import com.angler.pdftool.core.checkpoint.OverwriteJournal
import com.angler.pdftool.core.io.FileAccess
import com.angler.pdftool.ui.reader.PdfReaderActivity
import com.tom_roush.pdfbox.pdmodel.PDDocument
import java.io.File

/**
 * 水印（加水印 / 去水印）共用的保存流程：
 *
 * 1. 结束时先问**另存 / 覆盖**
 * 2. 覆盖走 OverwriteJournal 安全流程（先备份 → 写 → 回读校验 → 失败自动恢复）
 * 3. 存完给**「去预览」**，直接打开结果 PDF
 */
object WmSaveHelper {

    data class Saved(val ok: Boolean, val message: String? = null)

    /** 询问保存方式；原文件只读时只给「另存」 */
    fun askSaveMode(
        activity: AppCompatActivity,
        fileAccess: FileAccess,
        sourceUri: Uri?,
        onSaveAs: () -> Unit,
        onOverwrite: (Uri) -> Unit,
    ) {
        if (sourceUri == null) {
            onSaveAs()
            return
        }

        val writable = runCatching { fileAccess.canWrite(sourceUri) }.getOrDefault(false)
        val builder = AlertDialog.Builder(activity)
            .setTitle("保存方式")
            .setPositiveButton("另存为新文件") { _, _ -> onSaveAs() }
            .setNegativeButton(R.string.cancel, null)

        if (writable) {
            builder.setMessage("可以直接覆盖原文件（会先备份、写后回读校验，失败自动恢复），也可以另存为新文件。")
            builder.setNeutralButton("覆盖原文件") { _, _ -> onOverwrite(sourceUri) }
        } else {
            builder.setMessage("原文件是只读的（或权限不足），只能另存为新文件。")
        }
        builder.show()
    }

    /**
     * 把处理结果写到目标位置。
     *
     * @param expectedPages 期望页数（覆盖时用于回读校验）
     */
    fun write(
        activity: AppCompatActivity,
        fileAccess: FileAccess,
        work: File,
        targetUri: Uri,
        overwrite: Boolean,
        expectedPages: Int,
    ): Saved {
        if (!overwrite) {
            return try {
                fileAccess.openOutput(targetUri).use { o ->
                    work.inputStream().use { i -> i.copyTo(o) }
                }
                Saved(true)
            } catch (e: Throwable) {
                Saved(false, "写入失败：${e.message}")
            }
        }

        val resolver: ContentResolver = activity.contentResolver
        val backup = File(fileAccess.backupDir, "backup_${System.currentTimeMillis()}.pdf")

        // 动原文件之前先写 journal：进程若被杀，下次启动能识别并恢复
        runCatching {
            OverwriteJournal.begin(activity.applicationContext, targetUri, backup, expectedPages)
        }
        runCatching {
            resolver.openInputStream(targetUri)?.use { i ->
                backup.parentFile?.mkdirs()
                backup.outputStream().use { o -> i.copyTo(o) }
            }
        }

        fun restore() {
            runCatching {
                backup.takeIf { it.exists() }?.inputStream()?.use { i ->
                    resolver.openOutputStream(targetUri)?.use { o -> i.copyTo(o) }
                }
            }
            runCatching { OverwriteJournal.commit(activity.applicationContext) }
        }

        return try {
            fileAccess.openOutput(targetUri).use { o ->
                work.inputStream().use { i -> i.copyTo(o) }
            }
            val outPages = runCatching {
                resolver.openInputStream(targetUri)?.use { i ->
                    PDDocument.load(i).use { it.numberOfPages }
                }
            }.getOrNull()

            if (outPages != expectedPages) {
                restore()
                Saved(false, "覆盖后回读校验失败（页数 $outPages / 期望 $expectedPages），已从备份恢复")
            } else {
                runCatching { OverwriteJournal.commit(activity.applicationContext) }
                runCatching { backup.delete() }
                Saved(true)
            }
        } catch (e: Throwable) {
            restore()
            Saved(false, "覆盖失败：${e.message}（已从备份恢复）")
        }
    }

    /** 完成对话框：带「去预览」 */
    fun showDone(
        activity: AppCompatActivity,
        title: String,
        message: String,
        previewUri: Uri?,
        previewTitle: String,
    ) {
        val builder = AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("去预览", null)
            .setNegativeButton("完成", null)

        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (previewUri == null) {
                    dialog.dismiss()
                    return@setOnClickListener
                }
                dialog.dismiss()
                openPreview(activity, previewUri, previewTitle)
            }
        }
        dialog.show()
    }

    fun openPreview(activity: Activity, uri: Uri, title: String) {
        activity.startActivity(
            Intent(activity, PdfReaderActivity::class.java).apply {
                putExtra(PdfReaderActivity.EXTRA_URI, uri.toString())
                putExtra(PdfReaderActivity.EXTRA_TITLE, title)
            },
        )
    }
}