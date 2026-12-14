package com.angler.pdftool.core.pdf

/**
 * PDF 打开失败的统一中文文案映射。
 *
 * 背景：PDFBox 与 `android.graphics.pdf.PdfRenderer` 抛出的英文异常会被直接
 * 显示给用户（如 `Cannot decrypt PDF, the password is incorrect`、
 * `password required or incorrect password`），体验很差。
 * 这里按异常类型 + 消息关键字统一成中文。
 */
object PdfError {

    /** 统一的用户可读文案 */
    const val MSG_NEED_PASSWORD = "这个 PDF 需要密码"
    const val MSG_BROKEN = "文件可能已损坏或不是有效的 PDF"
    const val MSG_PREFIX = "无法打开 PDF"

    /** 是否「需要密码 / 密码错误」类错误 */
    fun isPasswordError(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            val cls = cur.javaClass.simpleName
            if (cls.contains("InvalidPassword", ignoreCase = true)) return true

            val msg = cur.message?.lowercase().orEmpty()
            if (
                msg.contains("password") ||
                msg.contains("cannot decrypt") ||
                msg.contains("decrypt pdf")
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    /** 是否「文件损坏 / 不是 PDF」类错误 */
    fun isBrokenFile(t: Throwable): Boolean {
        val msg = (t.message ?: "").lowercase()
        return msg.contains("not a pdf") ||
            msg.contains("header") ||
            msg.contains("eof") ||
            msg.contains("end-of-file") ||
            msg.contains("invalid") ||
            msg.contains("corrupt") ||
            msg.contains("format")
    }

    /**
     * 统一中文文案。
     *
     * - 需要密码 → 「这个 PDF 需要密码」
     * - 损坏 → 「文件可能已损坏或不是有效的 PDF」
     * - 其它 → 「无法打开 PDF：<原始消息>」（若原始消息是英文长句，也不再加前缀重复）
     */
    fun userMessage(t: Throwable): String = when {
        isPasswordError(t) -> MSG_NEED_PASSWORD
        isBrokenFile(t) -> MSG_BROKEN
        else -> {
            val raw = t.message?.trim().orEmpty()
            if (raw.isEmpty() || raw.all { it.code < 128 }) {
                if (raw.isEmpty()) MSG_PREFIX else "$MSG_PREFIX：$raw"
            } else {
                "$MSG_PREFIX：$raw"
            }
        }
    }

    /** 打开成功但需要密码时给用户的操作提示 */
    const val HINT_GO_DECRYPT = "需要先用「解密」移除密码后才能在这里打开。"

    const val HINT_SKIPPED_LOCKED = "需要密码，已跳过"
}