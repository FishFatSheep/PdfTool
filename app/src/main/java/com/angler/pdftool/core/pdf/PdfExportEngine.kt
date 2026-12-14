package com.angler.pdftool.core.pdf

import android.net.Uri
import com.angler.pdftool.core.io.FileAccess
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import java.io.File

/**
 * PDF 创建 / 保存 / 校验的统一入口。
 */
class PdfExportEngine(private val fileAccess: FileAccess) {

    fun newDocument(memory: MemoryUsageSetting): PDDocument = PDDocument(memory)

    /** 保存到本地临时文件（之后再搬运到目标位置） */
    fun saveToFile(doc: PDDocument, out: File) {
        out.parentFile?.mkdirs()
        doc.save(out)
    }

    /** 保存到 SAF 目标 URI */
    fun saveToUri(doc: PDDocument, uri: Uri) {
        fileAccess.openOutput(uri).use { doc.save(it) }
    }

    /** 把本地文件复制到 SAF 目标 URI */
    fun copyToUri(src: File, uri: Uri) {
        fileAccess.openOutput(uri).use { out -> src.inputStream().use { it.copyTo(out) } }
    }

    /**
     * 校验一个 PDF 是否「可读且页数正确」。
     * 用于导出后回读校验、写入前预检。
     */
    fun validate(file: File, expectedPages: Int? = null): ValidationResult {
        return try {
            PDDocument.load(file).use { doc ->
                val pages = doc.numberOfPages
                if (pages <= 0) return ValidationResult(false, "页数为 0")
                if (expectedPages != null && pages != expectedPages) {
                    return ValidationResult(false, "页数不符：期望 $expectedPages，实际 $pages")
                }
                ValidationResult(true, null)
            }
        } catch (e: Throwable) {
            ValidationResult(false, "无法打开：${e.message}")
        }
    }

    data class ValidationResult(val ok: Boolean, val message: String?)

    companion object {
        /** 估算输出体积：导入内容之和约等于源大小之和 × 1.3（经验值） */
        fun estimateOutputBytes(totalSourceBytes: Long): Long = (totalSourceBytes * 13 / 10)
    }
}