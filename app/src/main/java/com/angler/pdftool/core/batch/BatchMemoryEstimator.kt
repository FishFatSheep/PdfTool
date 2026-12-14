package com.angler.pdftool.core.batch

import android.app.ActivityManager
import android.content.Context

/**
 * 批次前内存评估（纯计算 + 少量系统 API）。
 *
 * 估算方式：`峰值 = max(60MB 基线, 文件大小 × 系数)`。
 * 系数按操作类型取保守值，实际运行时还有 [BatchRunner] 的实时守护兜底。
 */
object BatchMemoryEstimator {

    const val MB = 1024L * 1024L

    /** PDFBox 载入 + 引擎自身基线 */
    const val BASELINE_BYTES = 60L * MB

    /** 安全线：峰值 ≤ 可用 × 0.35 */
    const val SAFE_RATIO = 0.35

    /** 危险线：峰值 > 可用 × 0.6 */
    const val DANGER_RATIO = 0.6

    fun factor(op: BatchOp): Float = when (op) {
        BatchOp.WATERMARK -> 2.5f
        BatchOp.REMOVE_WATERMARK -> 3.0f
        BatchOp.DECRYPT -> 2.0f
        BatchOp.ENCRYPT -> 2.0f
    }

    /** 单文件峰值估算 */
    fun peakBytes(fileSizeBytes: Long, op: BatchOp): Long {
        val size = fileSizeBytes.coerceAtLeast(0L)
        val peak = (size * factor(op)).toLong()
        return maxOf(BASELINE_BYTES, peak)
    }

    fun riskLevel(maxPeakBytes: Long, availableBytes: Long): RiskLevel {
        if (availableBytes <= 0L) return RiskLevel.DANGER
        val ratio = maxPeakBytes.toDouble() / availableBytes.toDouble()
        return when {
            ratio <= SAFE_RATIO -> RiskLevel.SAFE
            ratio <= DANGER_RATIO -> RiskLevel.HIGH
            else -> RiskLevel.DANGER
        }
    }

    /**
     * 预计耗时（秒区间）。
     *
     * 有效吞吐：慢速约 0.8–1.5 MB/s（磁盘溢出），全速约 2–4 MB/s。
     * 每文件另有固定开销约 0.6 s。
     */
    fun secondsRange(totalBytes: Long, speed: BatchSpeed, files: Int): IntRange {
        val mb = totalBytes.toDouble() / MB
        val (slowRate, fastRate) = if (speed == BatchSpeed.SLOW) 0.8 to 1.5 else 2.0 to 4.0
        val overhead = files * 0.6
        val from = (mb / fastRate + overhead).toInt().coerceAtLeast(1)
        val to = (mb / slowRate + overhead).toInt().coerceAtLeast(from + 1)
        return from..to
    }

    /**
     * 批量评估。
     *
     * @param sizes 每个文件大小
     */
    fun estimate(
        sizes: List<Long>,
        op: BatchOp,
        availableBytes: Long,
        speed: BatchSpeed = BatchSpeed.SLOW,
    ): MemoryEstimate {
        val total = sizes.sum()
        val maxSize = sizes.maxOrNull() ?: 0L
        val maxPeak = peakBytes(maxSize, op)
        val range = secondsRange(total, speed, sizes.size)
        return MemoryEstimate(
            fileCount = sizes.size,
            totalBytes = total,
            maxFileBytes = maxSize,
            maxPeakBytes = maxPeak,
            availableBytes = availableBytes,
            risk = riskLevel(maxPeak, availableBytes),
            secondsFrom = range.first,
            secondsTo = range.last,
        )
    }

    /**
     * 当前可用内存：系统可用 与 本进程堆上限 取小。
     * 取小是因为：系统内存再多，单进程堆也受 `largeHeap` 上限约束。
     */
    fun readAvailableBytes(context: Context): Long {
        val sysAvail = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            info.availMem
        }.getOrDefault(0L)

        val heapMax = Runtime.getRuntime().maxMemory()
        val heapUsed = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
        val heapAvail = (heapMax - heapUsed).coerceAtLeast(0L)

        return when {
            sysAvail <= 0L -> heapAvail
            heapAvail <= 0L -> sysAvail
            else -> minOf(sysAvail, heapAvail)
        }
    }

    /** 运行期守护阈值 */
    const val STALL_BELOW_BYTES = 150L * MB
    const val TIGHT_BELOW_BYTES = 250L * MB

    fun describeBytes(bytes: Long): String = when {
        bytes >= 1024 * MB -> String.format(java.util.Locale.US, "%.1f GB", bytes.toDouble() / (1024 * MB))
        bytes >= MB -> "${bytes / MB} MB"
        else -> "${bytes / 1024} KB"
    }
}