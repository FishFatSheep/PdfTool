package com.angler.pdftool.core.batch

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.yield

/**
 * 批量串行执行器。
 *
 * 设计要点（对应方案 v2 §五）：
 * 1. **严格串行**：一个一个处理，每个完成立即释放（3 GB 设备并发必 OOM）
 * 2. **单个失败不中断**：异常记 FAILED，继续下一个
 * 3. **运行期内存守护**：每个文件开始前重读可用内存
 *    - 低于 150 MB → 回调 UI 决定 [StallAction]
 *    - 低于 250 MB → 提高延迟并降速
 * 4. **超预算跳过**：估算峰值 > 单文件上限 → SKIPPED
 * 5. **可取消**：取消后处理完当前项即停
 */
class BatchRunner(
    private val policy: BatchMemoryPolicy,
    /** 每项耗时后回调（主线程调用由调用方负责切线程） */
    private val onItem: (index: Int, item: BatchItem) -> Unit,
    /** 可用内存读取（便于测试注入） */
    private val availableBytes: () -> Long,
    /** 内存不足时的决策回调 */
    private val onStall: suspend (item: BatchItem, available: Long) -> StallAction,
    /** 实际处理单个文件；抛异常表示失败 */
    private val process: suspend (item: BatchItem) -> Unit,
) {

    enum class StallAction { WAIT, SKIP, CANCEL }

    /** 处理逻辑主动跳过（如「跳过需要密码的文件」） */
    class SkipException(message: String) : Exception(message)

    /** 一次运行的结果统计 */
    data class Summary(
        val success: Int,
        val failed: Int,
        val skipped: Int,
        val cancelled: Boolean,
    )

    /**
     * 运行指定下标集合（支持「只重试失败项」）。
     */
    suspend fun run(items: MutableList<BatchItem>, indices: List<Int>): Summary {
        var success = 0
        var failed = 0
        var skipped = 0

        for (index in indices) {
            if (!currentCoroutineContext().isActive) {
                return Summary(success, failed, skipped, cancelled = true)
            }
            val item = items.getOrNull(index) ?: continue

            // ---------- 1) 预算检查 ----------
            if (item.estimatedPeakBytes > policy.budgetBytes) {
                item.status = BatchStatus.SKIPPED
                item.message = "超出内存预算（估 ${BatchMemoryEstimator.describeBytes(item.estimatedPeakBytes)}）"
                skipped++
                onItem(index, item)
                continue
            }

            // ---------- 2) 运行期内存守护 ----------
            var avail = availableBytes()
            if (avail < BatchMemoryEstimator.STALL_BELOW_BYTES) {
                when (onStall(item, avail)) {
                    StallAction.CANCEL -> return Summary(success, failed, skipped, cancelled = true)
                    StallAction.SKIP -> {
                        item.status = BatchStatus.SKIPPED
                        item.message = "内存不足，已跳过（可用 ${BatchMemoryEstimator.describeBytes(avail)}）"
                        skipped++
                        onItem(index, item)
                        continue
                    }
                    StallAction.WAIT -> {
                        delay(5000)
                        yield()
                        avail = availableBytes()
                        if (avail < BatchMemoryEstimator.STALL_BELOW_BYTES) {
                            item.status = BatchStatus.SKIPPED
                            item.message = "等待后内存仍不足，已跳过"
                            skipped++
                            onItem(index, item)
                            continue
                        }
                    }
                }
            } else if (avail < BatchMemoryEstimator.TIGHT_BELOW_BYTES) {
                delay(1500)
            }

            // ---------- 3) 处理 ----------
            item.status = BatchStatus.RUNNING
            item.message = null
            onItem(index, item)

            val t0 = SystemClock.elapsedRealtime()
            try {
                process(item)
                item.status = BatchStatus.SUCCESS
                success++
            } catch (e: CancellationException) {
                item.status = BatchStatus.SKIPPED
                item.message = "已取消"
                skipped++
                item.elapsedMs = SystemClock.elapsedRealtime() - t0
                onItem(index, item)
                throw e
            } catch (e: SkipException) {
                item.status = BatchStatus.SKIPPED
                item.message = e.message
                skipped++
            } catch (e: Throwable) {
                item.status = BatchStatus.FAILED
                item.message = e.message ?: e.javaClass.simpleName
                failed++
            }
            item.elapsedMs = SystemClock.elapsedRealtime() - t0
            onItem(index, item)

            // ---------- 4) 降速间隔 ----------
            if (policy.interItemDelayMs > 0) {
                delay(policy.interItemDelayMs)
            } else {
                yield()
            }
        }

        return Summary(success, failed, skipped, cancelled = false)
    }

    companion object {
        fun pendingIndices(items: List<BatchItem>): List<Int> =
            items.indices.filter { items[it].status == BatchStatus.PENDING }

        fun failedIndices(items: List<BatchItem>): List<Int> =
            items.indices.filter { items[it].status == BatchStatus.FAILED }

        /** 失败项重置为待处理，便于重试 */
        fun resetFailed(items: MutableList<BatchItem>) {
            items.forEachIndexed { i, item ->
                if (item.status == BatchStatus.FAILED) {
                    items[i] = item.copy(status = BatchStatus.PENDING, message = null, elapsedMs = 0)
                }
            }
        }
    }
}