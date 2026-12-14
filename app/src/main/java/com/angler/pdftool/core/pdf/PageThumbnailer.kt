package com.angler.pdftool.core.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * 页面缩略图渲染（基于系统 PdfRenderer，零依赖、省内存）。
 *
 * 注意：PdfRenderer 需要可 seek 的文件描述符，
 * 所以必须使用已复制到 app 缓存里的本地 File，不能用 content:// 流。
 */
class PageThumbnailer {

    private var currentFile: File? = null
    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null

    /** 打开一个 PDF 用于渲染。重复打开同一文件会复用。 */
    @Synchronized
    fun open(file: File): Int {
        if (currentFile == file && renderer != null) {
            return renderer!!.pageCount
        }
        closeInternal()
        pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        renderer = PdfRenderer(pfd!!)
        currentFile = file
        return renderer!!.pageCount
    }

    /** 渲染第 index 页（0-based），高度约 targetHeightPx */
    @Synchronized
    fun render(index: Int, targetHeightPx: Int = 240): Bitmap? {
        val r = renderer ?: return null
        if (index < 0 || index >= r.pageCount) return null
        return runCatching {
            r.openPage(index).use { page ->
                val ratio = targetHeightPx.toFloat() / page.height
                val w = (page.width * ratio).toInt().coerceAtLeast(1)
                val h = (page.height * ratio).toInt().coerceAtLeast(1)
                // PdfRenderer 要求 ARGB_8888；用 RGB_565 会渲染失败（无声，返回空白）
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bmp
            }
        }.getOrNull()
    }

    @Synchronized
    fun close() = closeInternal()

    private fun closeInternal() {
        runCatching { renderer?.close() }
        runCatching { pfd?.close() }
        renderer = null
        pfd = null
        currentFile = null
    }
}