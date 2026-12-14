package com.angler.pdftool.core.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File
import kotlin.math.min

/**
 * 单文件 PDF 逐页渲染器（阅读器用）。
 *
 * 与 PageThumbnailer 的区别：
 *  - 支持按「目标矩形」等比渲染（阅读器要铺满屏幕）
 *  - 显式管理生命周期
 *
 * ⚠️ PdfRenderer 只接受 ARGB_8888，用 RGB_565 会静默渲染空白。
 */
class PdfPageRenderer(private val file: File) {

    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null

    val pageCount: Int
        get() {
            ensureOpen()
            return renderer?.pageCount ?: 0
        }

    private fun ensureOpen() {
        if (renderer == null) {
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            pfd = fd
            renderer = PdfRenderer(fd)
        }
    }

    /**
     * 渲染第 index 页（0-based），等比缩放到不超过 (maxW, maxH)。
     * 返回的 Bitmap 由调用方负责回收。
     */
    fun render(index: Int, maxW: Int, maxH: Int): Bitmap? {
        ensureOpen()
        val r = renderer ?: return null
        if (index < 0 || index >= r.pageCount) return null
        return runCatching {
            r.openPage(index).use { page ->
                val ratio = min(
                    maxW.toFloat() / page.width,
                    maxH.toFloat() / page.height,
                )
                val w = (page.width * ratio).toInt().coerceIn(1, maxW.coerceAtLeast(1))
                val h = (page.height * ratio).toInt().coerceIn(1, maxH.coerceAtLeast(1))
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bmp
            }
        }.getOrNull()
    }

    fun close() {
        runCatching { renderer?.close() }
        runCatching { pfd?.close() }
        renderer = null
        pfd = null
    }
}