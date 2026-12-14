package com.angler.pdftool.core.batch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchMemoryEstimatorTest {

    private val mb = BatchMemoryEstimator.MB

    @Test
    fun `去水印系数 3 倍`() {
        // 24 MB × 3 = 72 MB
        assertEquals(72 * mb, BatchMemoryEstimator.peakBytes(24 * mb, BatchOp.REMOVE_WATERMARK))
    }

    @Test
    fun `加水印系数 2_5 倍`() {
        assertEquals((40 * mb * 2.5).toLong(), BatchMemoryEstimator.peakBytes(40 * mb, BatchOp.WATERMARK))
    }

    @Test
    fun `小文件有 60MB 基线`() {
        assertEquals(BatchMemoryEstimator.BASELINE_BYTES, BatchMemoryEstimator.peakBytes(1024, BatchOp.DECRYPT))
    }

    @Test
    fun `风险分级三档`() {
        val avail = 1000 * mb
        // 300/1000 = 0.30 → 安全
        assertEquals(RiskLevel.SAFE, BatchMemoryEstimator.riskLevel(300 * mb, avail))
        // 450/1000 = 0.45 → 偏高
        assertEquals(RiskLevel.HIGH, BatchMemoryEstimator.riskLevel(450 * mb, avail))
        // 700/1000 = 0.70 → 危险
        assertEquals(RiskLevel.DANGER, BatchMemoryEstimator.riskLevel(700 * mb, avail))
    }

    @Test
    fun `可用内存为 0 视为危险`() {
        assertEquals(RiskLevel.DANGER, BatchMemoryEstimator.riskLevel(mb, 0))
    }

    @Test
    fun `自动预算取可用内存一半`() {
        val avail = 1000 * mb
        assertEquals(500 * mb, MemoryBudgetKind.AUTO.bytes(avail))
    }

    @Test
    fun `自动预算有 64MB 下限`() {
        assertEquals(64 * mb, MemoryBudgetKind.AUTO.bytes(10 * mb))
    }

    @Test
    fun `固定档位不受可用内存影响`() {
        assertEquals(128 * mb, MemoryBudgetKind.MB128.bytes(1000 * mb))
        assertEquals(256 * mb, MemoryBudgetKind.MB256.bytes(1000 * mb))
        assertEquals(512 * mb, MemoryBudgetKind.MB512.bytes(1000 * mb))
    }

    @Test
    fun `整体评估汇总`() {
        val sizes = listOf(2 * mb, 24 * mb, 5 * mb)
        val e = BatchMemoryEstimator.estimate(
            sizes = sizes,
            op = BatchOp.REMOVE_WATERMARK,
            availableBytes = 1000 * mb,
        )
        assertEquals(3, e.fileCount)
        assertEquals(31 * mb, e.totalBytes)
        assertEquals(24 * mb, e.maxFileBytes)
        assertEquals(72 * mb, e.maxPeakBytes)
        assertEquals(RiskLevel.SAFE, e.risk)
        assertTrue(e.secondsFrom >= 1)
        assertTrue(e.secondsTo > e.secondsFrom)
    }

    @Test
    fun `降速模式耗时更长`() {
        val sizes = listOf(100 * mb)
        val slow = BatchMemoryEstimator.secondsRange(100 * mb, BatchSpeed.SLOW, 1)
        val fast = BatchMemoryEstimator.secondsRange(100 * mb, BatchSpeed.FULL, 1)
        assertTrue(slow.last > fast.last)
    }

    @Test
    fun `内存描述可读`() {
        assertEquals("512 MB", BatchMemoryEstimator.describeBytes(512 * mb))
        assertTrue(BatchMemoryEstimator.describeBytes(1500 * mb).contains("GB"))
    }

    @Test
    fun `内存策略慢速有间隔全速无`() {
        val slow = BatchMemoryPolicy(256 * mb, BatchSpeed.SLOW)
        val full = BatchMemoryPolicy(256 * mb, BatchSpeed.FULL)
        assertTrue(slow.interItemDelayMs > 0)
        assertEquals(0L, full.interItemDelayMs)
    }
}