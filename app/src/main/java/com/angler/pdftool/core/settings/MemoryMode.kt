package com.angler.pdftool.core.settings

/**
 * 处理模式 —— 决定 PDFBox 的内存/磁盘分配策略。
 * 对应设计文档 4.5.4.1。
 */
enum class MemoryMode {
    /** 根据输入总量自动分级（默认） */
    AUTO,

    /** 速度优先：全内存，最快，但大文件有 OOM 风险 */
    SPEED,

    /** 内存优先：尽可能用磁盘，最稳，但慢 */
    LOW_MEMORY;
}

/** 临时文件上限的可选档位 */
enum class ScratchLimit(val bytes: Long, val label: String) {
    MB256(256L * 1024 * 1024, "256 MB"),
    MB512(512L * 1024 * 1024, "512 MB"),
    GB1(1024L * 1024 * 1024, "1 GB"),
    GB2(2048L * 1024 * 1024, "2 GB");

    companion object {
        fun fromBytes(b: Long): ScratchLimit =
            entries.firstOrNull { it.bytes == b } ?: MB512
    }
}