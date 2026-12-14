package com.angler.pdftool.core.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 密码/损坏异常的文案映射（统一 PDF 密码处理）。
 */
class PdfErrorTest {

    /** 模拟 PDFBox 的 InvalidPasswordException 消息 */
    private fun passwordError() = IllegalStateException("Cannot decrypt PDF, the password is incorrect")

    /** 模拟 PdfRenderer 的异常消息 */
    private fun rendererPasswordError() = java.io.IOException("password required or incorrect password")

    @Test
    fun `识别 PDFBox 密码错误`() {
        assertTrue(PdfError.isPasswordError(passwordError()))
        assertEquals(PdfError.MSG_NEED_PASSWORD, PdfError.userMessage(passwordError()))
    }

    @Test
    fun `识别 PdfRenderer 密码错误`() {
        assertTrue(PdfError.isPasswordError(rendererPasswordError()))
        assertEquals(PdfError.MSG_NEED_PASSWORD, PdfError.userMessage(rendererPasswordError()))
    }

    @Test
    fun `密码错误藏在 cause 里也能识别`() {
        val wrapped = RuntimeException("打开失败", IOException2(passwordError()))
        assertTrue(PdfError.isPasswordError(wrapped))
    }

    @Test
    fun `损坏文件文案`() {
        val e = java.io.IOException("Error: End-of-File, expected line")
        assertEquals(PdfError.MSG_BROKEN, PdfError.userMessage(e))
        assertFalse(PdfError.isPasswordError(e))
    }

    @Test
    fun `其它异常加中文前缀`() {
        val e = RuntimeException("some internal problem")
        val msg = PdfError.userMessage(e)
        assertTrue(msg.startsWith(PdfError.MSG_PREFIX))
        assertFalse(msg.contains("需要密码"))
    }

    @Test
    fun `无消息时给通用文案`() {
        assertEquals(PdfError.MSG_PREFIX, PdfError.userMessage(RuntimeException()))
    }

    @Test
    fun `提示文案存在`() {
        assertTrue(PdfError.HINT_GO_DECRYPT.contains("解密"))
        assertTrue(PdfError.HINT_SKIPPED_LOCKED.contains("跳过"))
    }

    /** 用来模拟嵌套 cause */
    private class IOException2(cause: Throwable) : java.io.IOException(cause)
}