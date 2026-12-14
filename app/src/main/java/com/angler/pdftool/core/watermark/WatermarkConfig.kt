package com.angler.pdftool.core.watermark

import com.angler.pdftool.core.font.FontProvider
import java.io.File

/** 水印类型 */
enum class WatermarkKind { TEXT, IMAGE }

/** 平铺/单个 */
enum class WatermarkLayout { TILE, SINGLE }

/** 页面范围（1-based，界面用） */
sealed interface PageSelection {
    data object All : PageSelection
    /** 从 from 到 to（含），1-based */
    data class Range(val from: Int, val to: Int) : PageSelection

    /** 归一化到 0-based 下标集合 */
    fun resolve(pageCount: Int): List<Int> = when (this) {
        All -> (0 until pageCount).toList()
        is Range -> {
            val a = (from - 1).coerceIn(0, pageCount - 1)
            val b = (to - 1).coerceIn(0, pageCount - 1)
            val lo = minOf(a, b)
            val hi = maxOf(a, b)
            (lo..hi).toList()
        }
    }

    fun label(pageCount: Int): String = when (this) {
        All -> "全部 $pageCount 页"
        is Range -> "第 $from–$to 页"
    }
}

/**
 * 水印配置。
 *
 * 文字水印与图片水印共用大部分参数，靠 [kind] 区分。
 */
data class WatermarkConfig(
    val kind: WatermarkKind = WatermarkKind.TEXT,

    // ---- 文字 ----
    val text: String = "机密",
    val family: FontProvider.Family = FontProvider.Family.SANS,
    val weight: Int = 400,
    /** 颜色 ARGB */
    val colorArgb: Int = 0xFF909090.toInt(),

    // ---- 图片 ----
    val imageFile: File? = null,

    /**
     * **水印大小**（文字与图片统一用这一个概念，都是「相对页面」的比例）：
     * - 文字：字号占**页面高度**的百分比（1–25）
     * - 图片：宽度占**页面宽度**的百分比（5–100）
     */
    val sizePct: Float = 6.5f,

    // ---- 通用 ----
    /** 透明度 0.05–1 */
    val alpha: Float = 0.28f,
    /** 旋转角度（度），逆时针 */
    val rotationDeg: Float = 45f,
    val layout: WatermarkLayout = WatermarkLayout.TILE,

    /** 平铺间距 pt */
    val hGapPt: Float = 220f,
    val vGapPt: Float = 170f,
    /** 平铺错位 pt */
    val hOffsetPt: Float = 0f,
    val vOffsetPt: Float = 0f,

    /** 单个模式：中心位置（归一化 0..1，页面左下为原点） */
    val centerXNorm: Float = 0.5f,
    val centerYNorm: Float = 0.5f,

    val selection: PageSelection = PageSelection.All,
) {
    /** 文字水印：由「占页高 %」换算成字号 pt */
    fun textSizePt(pageHeightPt: Float): Float = pageHeightPt * sizePct / 100f

    /** 图片水印：由「占页宽 %」换算成图片宽度 pt */
    fun imageWidthPt(pageWidthPt: Float): Float = pageWidthPt * sizePct / 100f

    fun normalized(): WatermarkConfig = copy(
        text = text.ifBlank { "保密" },
        sizePct = when (kind) {
            WatermarkKind.TEXT -> sizePct.coerceIn(MIN_TEXT_PCT, MAX_TEXT_PCT)
            WatermarkKind.IMAGE -> sizePct.coerceIn(MIN_IMAGE_PCT, MAX_IMAGE_PCT)
        },
        alpha = alpha.coerceIn(0.02f, 1f),
        rotationDeg = rotationDeg.coerceIn(-180f, 180f),
        hGapPt = hGapPt.coerceIn(20f, 1000f),
        vGapPt = vGapPt.coerceIn(20f, 1000f),
        hOffsetPt = hOffsetPt.coerceIn(-500f, 500f),
        vOffsetPt = vOffsetPt.coerceIn(-500f, 500f),
        centerXNorm = centerXNorm.coerceIn(0f, 1f),
        centerYNorm = centerYNorm.coerceIn(0f, 1f),
    )

    companion object {
        /** 文字水印大小范围（占页高 %） */
        const val MIN_TEXT_PCT = 1f
        const val MAX_TEXT_PCT = 25f

        /** 图片水印大小范围（占页宽 %） */
        const val MIN_IMAGE_PCT = 5f
        const val MAX_IMAGE_PCT = 100f

        /** 平铺预设：稀疏 / 中等 / 密集 */
        val SPARSE = 320f to 260f
        val MEDIUM = 220f to 170f
        val DENSE = 130f to 100f
    }
}