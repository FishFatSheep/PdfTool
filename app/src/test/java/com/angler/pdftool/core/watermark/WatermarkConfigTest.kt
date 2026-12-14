package com.angler.pdftool.core.watermark

import com.angler.pdftool.core.font.FontProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 水印：页面范围解析 + 配置夹紧（批次 4）。
 */
class WatermarkConfigTest {

    // ---------------------------------------------------------------- 页面范围

    @Test
    fun `全部页解析为 0-based 全量`() {
        assertEquals(listOf(0, 1, 2, 3), PageSelection.All.resolve(4))
    }

    @Test
    fun `范围解析为闭区间`() {
        assertEquals(listOf(1, 2), PageSelection.Range(2, 3).resolve(4))
    }

    @Test
    fun `范围倒序自动纠正`() {
        assertEquals(listOf(0, 1, 2), PageSelection.Range(3, 1).resolve(4))
    }

    @Test
    fun `范围越界被夹紧`() {
        assertEquals(listOf(0, 1, 2, 3), PageSelection.Range(0, 99).resolve(4))
        assertEquals(listOf(0), PageSelection.Range(-5, -1).resolve(4))
    }

    @Test
    fun `范围标签`() {
        assertEquals("第 2–3 页", PageSelection.Range(2, 3).label(4))
        assertEquals("全部 4 页", PageSelection.All.label(4))
    }

    // ---------------------------------------------------------------- 配置夹紧

    @Test
    fun `透明度与角度被夹紧`() {
        val c = WatermarkConfig(alpha = 5f, rotationDeg = 400f).normalized()
        assertTrue(c.alpha <= 1f)
        assertTrue(c.alpha >= 0.02f)
        assertTrue(c.rotationDeg <= 180f)
    }

    @Test
    fun `文字水印大小按页高比例夹紧`() {
        val big = WatermarkConfig(kind = WatermarkKind.TEXT, sizePct = 999f).normalized()
        assertEquals(WatermarkConfig.MAX_TEXT_PCT, big.sizePct, 0.001f)
        val small = WatermarkConfig(kind = WatermarkKind.TEXT, sizePct = 0.01f).normalized()
        assertEquals(WatermarkConfig.MIN_TEXT_PCT, small.sizePct, 0.001f)
    }

    @Test
    fun `图片水印大小按页宽比例夹紧`() {
        val big = WatermarkConfig(kind = WatermarkKind.IMAGE, sizePct = 999f).normalized()
        assertEquals(WatermarkConfig.MAX_IMAGE_PCT, big.sizePct, 0.001f)
        val small = WatermarkConfig(kind = WatermarkKind.IMAGE, sizePct = 0.01f).normalized()
        assertEquals(WatermarkConfig.MIN_IMAGE_PCT, small.sizePct, 0.001f)
    }

    @Test
    fun `水印大小换算成 pt`() {
        // A4 高 841.89pt，6.5% ≈ 54.7pt
        val c = WatermarkConfig(kind = WatermarkKind.TEXT, sizePct = 6.5f)
        assertEquals(54.72f, c.textSizePt(841.89f), 0.1f)
        // A4 宽 595.28pt，30% ≈ 178.6pt
        val i = WatermarkConfig(kind = WatermarkKind.IMAGE, sizePct = 30f)
        assertEquals(178.58f, i.imageWidthPt(595.28f), 0.1f)
    }

    @Test
    fun `同一比例在不同页面尺寸下等比`() {
        val c = WatermarkConfig(kind = WatermarkKind.TEXT, sizePct = 10f)
        val a4 = c.textSizePt(841.89f)   // A4 高
        val a5 = c.textSizePt(595.28f)   // A5 高
        // A4 高 / A5 高 = √2
        assertEquals(1.414f, a4 / a5, 0.01f)
        // 同一比例下，字号自动随页面高度缩放
        assertEquals(84.19f, a4, 0.1f)
        assertEquals(59.53f, a5, 0.1f)
    }

    @Test
    fun `间距被夹紧`() {
        val c = WatermarkConfig(hGapPt = 1f, vGapPt = 99999f).normalized()
        assertTrue(c.hGapPt >= 20f)
        assertTrue(c.vGapPt <= 1000f)
    }

    @Test
    fun `中心位置归一化到 0 到 1`() {
        val c = WatermarkConfig(centerXNorm = -3f, centerYNorm = 9f).normalized()
        assertEquals(0f, c.centerXNorm, 0.001f)
        assertEquals(1f, c.centerYNorm, 0.001f)
    }

    @Test
    fun `空文字给兜底内容`() {
        assertEquals("保密", WatermarkConfig(text = "   ").normalized().text)
    }

    @Test
    fun `默认配置可直接导出`() {
        val c = WatermarkConfig().normalized()
        assertEquals(WatermarkKind.TEXT, c.kind)
        assertEquals(WatermarkLayout.TILE, c.layout)
        assertTrue(c.alpha in 0.02f..1f)
        assertTrue(c.sizePct in WatermarkConfig.MIN_TEXT_PCT..WatermarkConfig.MAX_TEXT_PCT)
    }



    // ---------------------------------------------------------------- 平铺偏移

    @Test
    fun `平铺偏移被保留`() {
        val c = WatermarkConfig(hOffsetPt = 55f, vOffsetPt = 35f).normalized()
        assertEquals(55f, c.hOffsetPt, 0.001f)
        assertEquals(35f, c.vOffsetPt, 0.001f)
    }

    @Test
    fun `平铺偏移越界被夹紧`() {
        val c = WatermarkConfig(hOffsetPt = 9999f, vOffsetPt = -9999f).normalized()
        assertEquals(500f, c.hOffsetPt, 0.001f)
        assertEquals(-500f, c.vOffsetPt, 0.001f)
    }

    @Test
    fun `偏移为 0 时图案从页面边角起始`() {
        val c = WatermarkConfig(hOffsetPt = 0f, vOffsetPt = 0f).normalized()
        assertEquals(0f, c.hOffsetPt, 0.001f)
        assertEquals(0f, c.vOffsetPt, 0.001f)
    }

    // ---------------------------------------------------------------- 预设

    @Test
    fun `平铺预设保持稀疏到密集递减`() {
        assertTrue(WatermarkConfig.SPARSE.first > WatermarkConfig.MEDIUM.first)
        assertTrue(WatermarkConfig.MEDIUM.first > WatermarkConfig.DENSE.first)
        assertTrue(WatermarkConfig.SPARSE.second > WatermarkConfig.DENSE.second)
    }
}