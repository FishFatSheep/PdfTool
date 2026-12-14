package com.angler.pdftool.core.pdf

import com.angler.pdftool.core.settings.MemoryMode
import com.angler.pdftool.core.settings.ScratchLimit
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import java.io.File

/**
 * PDFBox 内存/磁盘分配策略工厂 —— 「以时间换空间」的核心。
 * 对应设计文档 4.5.3 / 4.5.4。
 *
 * 要点：
 *  1. 必须 setTempDir() 指到 app 私有目录，Android 默认临时目录通常不可写。
 *  2. 堆占用被封顶在主内存上限内，与 PDF 总大小无关。
 */
object MemoryProfile {

    private const val MB = 1024L * 1024L

    /** 自动模式的分级阈值 */
    private const val THRESHOLD_SMALL = 40L * MB
    private const val THRESHOLD_MEDIUM = 150L * MB
    private const val THRESHOLD_LARGE = 500L * MB

    /**
     * @param totalBytes 预计输入总量（所有源文件大小之和）
     * @param scratchDir 磁盘溢出的临时目录（必须是 app 私有可写目录）
     * @param mode       用户设置的处理模式
     * @param scratchLimit 临时文件上限
     */
    fun pick(
        totalBytes: Long,
        scratchDir: File,
        mode: MemoryMode = MemoryMode.AUTO,
        scratchLimit: ScratchLimit = ScratchLimit.MB512,
    ): MemoryUsageSetting {
        scratchDir.mkdirs()
        val limit = scratchLimit.bytes

        val setting = when (mode) {
            MemoryMode.SPEED -> MemoryUsageSetting.setupMainMemoryOnly()

            MemoryMode.LOW_MEMORY ->
                MemoryUsageSetting.setupMixed(8L * MB, limit)

            MemoryMode.AUTO -> when {
                totalBytes < THRESHOLD_SMALL ->
                    MemoryUsageSetting.setupMainMemoryOnly()

                totalBytes < THRESHOLD_MEDIUM ->
                    MemoryUsageSetting.setupMixed(24L * MB, limit)

                totalBytes < THRESHOLD_LARGE ->
                    MemoryUsageSetting.setupMixed(12L * MB, limit)

                else ->
                    MemoryUsageSetting.setupTempFileOnly(limit)
            }
        }
        return setting.setTempDir(scratchDir)
    }

    /** 供预览/校验用：永远只占内存即可 */
    fun mainMemoryOnly(scratchDir: File): MemoryUsageSetting =
        MemoryUsageSetting.setupMainMemoryOnly().setTempDir(scratchDir)

    fun describe(mode: MemoryMode): String = when (mode) {
        MemoryMode.AUTO -> "自动"
        MemoryMode.SPEED -> "速度优先（全内存）"
        MemoryMode.LOW_MEMORY -> "内存优先（磁盘溢出 8MB）"
    }
}