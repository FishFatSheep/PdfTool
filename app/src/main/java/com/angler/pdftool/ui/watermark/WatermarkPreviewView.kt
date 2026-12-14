package com.angler.pdftool.ui.watermark

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.angler.pdftool.core.font.FontProvider
import com.angler.pdftool.core.watermark.WatermarkConfig
import com.angler.pdftool.core.watermark.WatermarkKind
import com.angler.pdftool.core.watermark.WatermarkLayout
import kotlin.math.min

/**
 * 水印预览：页面位图 + 按配置叠加的水印（与导出引擎同一套几何）。
 *
 * 坐标：引擎用「显示空间 pt，y 向上」；这里把 y 翻成视图坐标。
 */
class WatermarkPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var pageBitmap: Bitmap? = null
    private var pageW = 595.28f
    private var pageH = 841.89f
    private var config: WatermarkConfig? = null
    private var wmBitmap: Bitmap? = null

    private val pagePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val imgPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val dst = RectF()
    private val rect = RectF()
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66000000 }

    fun setPage(bmp: Bitmap?, widthPt: Float, heightPt: Float) {
        pageBitmap = bmp
        pageW = widthPt
        pageH = heightPt
        invalidate()
    }

    fun setConfig(cfg: WatermarkConfig?, image: Bitmap?) {
        config = cfg
        wmBitmap = image
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = pageBitmap ?: return
        val pad = 10f * resources.displayMetrics.density

        // 页面按比例铺满
        val availW = width - pad * 2
        val availH = height - pad * 2
        if (availW <= 0 || availH <= 0) return
        val scale = min(availW / pageW, availH / pageH)
        val w = pageW * scale
        val h = pageH * scale
        val left = (width - w) / 2f
        val top = (height - h) / 2f
        rect.set(left, top, left + w, top + h)

        canvas.drawRect(left + 3, top + 3, left + w + 3, top + h + 3, shadow)
        canvas.drawBitmap(bmp, null, rect, pagePaint)

        val cfg = config ?: return
        canvas.save()
        canvas.clipRect(rect)

        when (cfg.kind) {
            WatermarkKind.TEXT -> drawText(canvas, cfg, scale)
            WatermarkKind.IMAGE -> drawImage(canvas, cfg, scale)
        }

        canvas.restore()
    }

    private fun drawText(canvas: Canvas, cfg: WatermarkConfig, scale: Float) {
        val tf = FontProvider.typefaceFor(context, cfg.family, cfg.weight)
        textPaint.typeface = tf
        textPaint.textSize = cfg.textSizePt(pageH) * scale
        textPaint.color = cfg.colorArgb
        textPaint.alpha = (cfg.alpha * 255).toInt().coerceIn(0, 255)

        val tw = textPaint.measureText(cfg.text)
        val fm = textPaint.fontMetrics
        val baselineOffset = -(fm.ascent + fm.descent) / 2f

        fun one(cxPt: Float, cyPt: Float) {
            val vx = rect.left + cxPt * scale
            val vy = rect.top + (pageH - cyPt) * scale
            canvas.save()
            canvas.rotate(-cfg.rotationDeg, vx, vy)
            canvas.drawText(cfg.text, vx - tw / 2f, vy + baselineOffset, textPaint)
            canvas.restore()
        }

        if (cfg.layout == WatermarkLayout.SINGLE) {
            one(cfg.centerXNorm * pageW, cfg.centerYNorm * pageH)
        } else {
            val stepX = cfg.hGapPt
            val stepY = cfg.vGapPt
            var y = cfg.vOffsetPt - stepY
            while (y < pageH + stepY) {
                var x = cfg.hOffsetPt - stepX
                while (x < pageW + stepX) {
                    one(x, y)
                    x += stepX
                }
                y += stepY
            }
        }
    }

    private fun drawImage(canvas: Canvas, cfg: WatermarkConfig, scale: Float) {
        val bmp = wmBitmap ?: return
        imgPaint.alpha = (cfg.alpha * 255).toInt().coerceIn(0, 255)
        val iwPt = cfg.imageWidthPt(pageW)
        val ihPt = iwPt * bmp.height.toFloat() / bmp.width.toFloat()
        val iw = iwPt * scale
        val ih = ihPt * scale

        fun one(cxPt: Float, cyPt: Float) {
            val vx = rect.left + cxPt * scale
            val vy = rect.top + (pageH - cyPt) * scale
            canvas.save()
            canvas.rotate(-cfg.rotationDeg, vx, vy)
            // 必须用目标矩形缩放，否则 drawBitmap(bmp, matrix) 会按原始像素绘制，
            // 只改矩阵的平移量 → 看起来只是「平移」而不是「放大缩小」
            dst.set(vx - iw / 2f, vy - ih / 2f, vx + iw / 2f, vy + ih / 2f)
            canvas.drawBitmap(bmp, null, dst, imgPaint)
            canvas.restore()
        }

        if (cfg.layout == WatermarkLayout.SINGLE) {
            one(cfg.centerXNorm * pageW, cfg.centerYNorm * pageH)
        } else {
            val stepX = cfg.hGapPt
            val stepY = cfg.vGapPt
            var y = cfg.vOffsetPt - stepY
            while (y < pageH + stepY) {
                var x = cfg.hOffsetPt - stepX
                while (x < pageW + stepX) {
                    one(x, y)
                    x += stepX
                }
                y += stepY
            }
        }
    }
}