package com.angler.pdftool.core.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import androidx.exifinterface.media.ExifInterface
import com.caverock.androidsvg.SVG
import java.io.File

/**
 * 多格式图片解码（设计文档 6.4）。
 *
 * 支持：JPEG / PNG / WebP / GIF(首帧) / BMP / HEIF-HEIC / SVG
 * 不支持：TIFF（无可用库，见文档 5.4）
 *
 * 关键：**两步解码**，先读尺寸再算 inSampleSize，避免 12MP 照片直接吃 48MB 堆。
 */
object ImageDecoder {

    data class Result(val bitmap: Bitmap?, val error: String? = null)

    /** 仅探测是否是 SVG */
    fun isSvg(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val head = ByteArray(512)
            val n = input.read(head)
            val s = String(head, 0, n.coerceAtLeast(0), Charsets.UTF_8).trimStart()
            s.startsWith("<?xml") && s.contains("<svg", ignoreCase = true) ||
                s.startsWith("<svg", ignoreCase = true)
        }
    }.getOrDefault(false)

    /**
     * 只探测尺寸，不解码像素（用于「统一宽度/高度」先算出基准值）。
     * @return (宽, 高)，失败返回 null
     */
    fun probeSize(file: File): Pair<Int, Int>? {
        if (!file.exists() || file.length() == 0L) return null

        if (isSvg(file)) {
            return runCatching {
                val svg = file.inputStream().use { SVG.getFromInputStream(it) }
                val w = if (svg.documentWidth > 0) svg.documentWidth.toInt() else 600
                val h = if (svg.documentHeight > 0) svg.documentHeight.toInt() else 600
                w to h
            }.getOrNull()
        }

        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth > 0 && bounds.outHeight > 0) bounds.outWidth to bounds.outHeight
            else null
        }.getOrNull()
    }

    /**
     * 解码图片为 Bitmap。
     * @param maxEdgePx 长边上限（等比缩放），用于控制内存
     * @param applyExif  是否按 EXIF 方向旋转（手机照片通常需要）
     */
    fun decode(file: File, maxEdgePx: Int = 2480, applyExif: Boolean = true): Result {
        if (!file.exists() || file.length() == 0L) return Result(null, "文件不存在或为空")

        if (isSvg(file)) return decodeSvg(file, maxEdgePx)

        return try {
            // 第一步：只读尺寸
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return Result(null, "无法识别的图片格式")
            }

            // 第二步：算采样率
            val opts = BitmapFactory.Options().apply {
                inJustDecodeBounds = false
                inSampleSize = calcSampleSize(bounds.outWidth, bounds.outHeight, maxEdgePx)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val raw = BitmapFactory.decodeFile(file.absolutePath, opts)
                ?: return Result(null, "解码失败")

            val rotated = if (applyExif) applyExifRotation(file, raw) else raw
            Result(rotated)
        } catch (e: Throwable) {
            Result(null, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun calcSampleSize(w: Int, h: Int, maxEdge: Int): Int {
        var sample = 1
        var longest = maxOf(w, h)
        while (longest / 2 >= maxEdge) {
            longest /= 2
            sample *= 2
        }
        return sample
    }

    private fun applyExifRotation(file: File, bmp: Bitmap): Bitmap {
        return try {
            val exif = ExifInterface(file.absolutePath)
            val orientation = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
            )
            val matrix = android.graphics.Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                else -> return bmp
            }
            val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
            if (out !== bmp) bmp.recycle()
            out
        } catch (_: Throwable) {
            bmp
        }
    }

    /** SVG 渲染成位图（按目标长边等比放大/缩小） */
    private fun decodeSvg(file: File, maxEdgePx: Int): Result {
        return try {
            val svg = file.inputStream().use { SVG.getFromInputStream(it) }
            val docW = if (svg.documentWidth > 0) svg.documentWidth else 600f
            val docH = if (svg.documentHeight > 0) svg.documentHeight else 600f
            val ratio = maxEdgePx / maxOf(docW, docH)
            val w = (docW * ratio).toInt().coerceAtLeast(1)
            val h = (docH * ratio).toInt().coerceAtLeast(1)

            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.WHITE)   // SVG 通常无背景
            svg.renderToCanvas(canvas)
            Result(bmp)
        } catch (e: Throwable) {
            Result(null, "SVG 渲染失败：${e.message}")
        }
    }
}