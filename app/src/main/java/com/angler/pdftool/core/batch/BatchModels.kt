package com.angler.pdftool.core.batch

import android.net.Uri
import com.angler.pdftool.core.security.PdfSecurity
import com.angler.pdftool.core.watermark.WatermarkConfig

/** 批量支持的操作 */
enum class BatchOp(val label: String, val defaultSuffix: String) {
    WATERMARK("加水印", "_水印"),
    REMOVE_WATERMARK("去水印", "_去水印"),
    DECRYPT("解密", "_已解密"),
    ENCRYPT("加密", "_已加密"),
}

enum class BatchStatus { PENDING, RUNNING, SUCCESS, FAILED, SKIPPED }

/** 队列中的单个文件 */
data class BatchItem(
    val uri: Uri,
    val displayName: String,
    /** 源文件大小（评估用） */
    val sizeBytes: Long,
    /** 预计峰值内存 */
    val estimatedPeakBytes: Long,
    /** 预检：需要打开密码 */
    val locked: Boolean = false,
    /** 预检：文件损坏 / 无法打开 */
    val broken: Boolean = false,
    var status: BatchStatus = BatchStatus.PENDING,
    var message: String? = null,
    var elapsedMs: Long = 0,
)

/** 内存风险等级 */
enum class RiskLevel { SAFE, HIGH, DANGER }

/** 批次前内存评估结果 */
data class MemoryEstimate(
    val fileCount: Int,
    val totalBytes: Long,
    val maxFileBytes: Long,
    val maxPeakBytes: Long,
    val availableBytes: Long,
    val risk: RiskLevel,
    /** 预计耗时（秒）区间 */
    val secondsFrom: Int,
    val secondsTo: Int,
) {
    val safe: Boolean get() = risk == RiskLevel.SAFE
}

/** 单文件内存上限档位 */
enum class MemoryBudgetKind(val label: String) {
    AUTO("自动（可用内存 50%）"),
    MB128("128 MB"),
    MB256("256 MB"),
    MB512("512 MB");

    fun bytes(availableBytes: Long): Long = when (this) {
        AUTO -> (availableBytes / 2).coerceAtLeast(64L * 1024 * 1024)
        MB128 -> 128L * 1024 * 1024
        MB256 -> 256L * 1024 * 1024
        MB512 -> 512L * 1024 * 1024
    }
}

/** 处理策略 */
enum class BatchSpeed(val label: String) {
    SLOW("自动降速（推荐）"),
    FULL("全速（更快，但大文件更易失败）"),
}

/** 本批次的内存策略 */
data class BatchMemoryPolicy(
    /** 单文件内存上限 */
    val budgetBytes: Long,
    val speed: BatchSpeed,
) {
    val slowMode: Boolean get() = speed == BatchSpeed.SLOW
    val interItemDelayMs: Long get() = if (slowMode) 500L else 0L
}

/** 解密时的密码策略 */
enum class PasswordStrategy(val label: String) {
    UNIFIED("统一使用一个密码"),
    ASK_EACH("每个文件让我输入"),
    SKIP_LOCKED("跳过需要密码的文件"),
}

/** 各操作的批量参数 */
sealed interface BatchConfig {
    data class Watermark(val config: WatermarkConfig) : BatchConfig

    data class RemoveWatermark(
        /** true = 自动删除所有注释型 + 对象型水印 */
        val autoAnnotAndXobj: Boolean,
        /** auto=false 时：要删除的水印文字 */
        val text: String,
        /** 删除整块 BT/ET（否则只删 Tj/TJ） */
        val wholeBlock: Boolean,
    ) : BatchConfig

    data class Decrypt(
        val strategy: PasswordStrategy,
        /** UNIFIED 模式下的密码 */
        val password: String,
    ) : BatchConfig

    data class Encrypt(
        val openPassword: String,
        val ownerPassword: String,
        val keyLength: Int,
        val allowed: Set<PdfSecurity.Allow>,
    ) : BatchConfig
}