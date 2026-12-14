package com.angler.pdftool.core.batch

/**
 * 批量输出的命名规则（纯逻辑，可单测）。
 *
 * - 默认：`原名_后缀.pdf`（如 `合同_水印.pdf`）
 * - 重名冲突：`合同_水印 (1).pdf`、`合同_水印 (2).pdf`…
 * - 非法字符 `\ / : * ? " < > |` 与换行替换成 `_`
 * - 名字过长截断（保留 `.pdf`）
 */
object BatchNaming {

    /** Windows / Android 文件系统都不接受的字符 + 控制字符 */
    private val ILLEGAL = Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]")

    const val MAX_NAME_LEN = 100

    /** 去掉 `.pdf` 扩展名 */
    fun baseName(sourceName: String): String =
        sourceName.replace(Regex("(?i)\\.pdf$"), "").ifBlank { "文件" }

    /** 清洗用户输入的后缀：非法字符替换、去首尾空白 */
    fun cleanSuffix(suffix: String): String =
        ILLEGAL.replace(suffix.trim(), "_")

    /** 生成输出文件名（含扩展名，未去重） */
    fun build(sourceName: String, suffix: String): String {
        val clean = cleanSuffix(suffix)
        val base = ILLEGAL.replace(baseName(sourceName), "_")
        val name = if (clean.isEmpty()) "$base.pdf" else "$base$clean.pdf"
        return truncate(name)
    }

    /**
     * 去重：如果 [taken] 里已有同名，追加 ` (1)`、` (2)`…
     *
     * @param taken 已存在的文件名集合（不含本次新建的）
     */
    fun unique(desired: String, taken: Set<String>): String {
        if (desired !in taken) return desired
        val dot = desired.lastIndexOf('.')
        val stem = if (dot > 0) desired.substring(0, dot) else desired
        val ext = if (dot > 0) desired.substring(dot) else ""

        var i = 1
        while (true) {
            val candidate = truncate("$stem ($i)$ext")
            if (candidate !in taken) return candidate
            i++
            if (i > 9999) return candidate
        }
    }

    /** 截断过长文件名，保留扩展名 */
    fun truncate(name: String, maxLen: Int = MAX_NAME_LEN): String {
        if (name.length <= maxLen) return name
        val dot = name.lastIndexOf('.')
        val ext = if (dot > 0 && name.length - dot <= 6) name.substring(dot) else ""
        val keep = (maxLen - ext.length).coerceAtLeast(1)
        return name.substring(0, keep) + ext
    }

    /** 按操作给默认后缀 */
    fun defaultSuffix(op: BatchOp): String = op.defaultSuffix
}