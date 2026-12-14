package com.angler.pdftool.core.batch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchNamingTest {

    @Test
    fun `去掉 pdf 扩展名`() {
        assertEquals("合同", BatchNaming.baseName("合同.pdf"))
        assertEquals("合同", BatchNaming.baseName("合同.PDF"))
        assertEquals("文件", BatchNaming.baseName(".pdf"))
    }

    @Test
    fun `默认后缀拼接`() {
        assertEquals("合同_水印.pdf", BatchNaming.build("合同.pdf", "_水印"))
        assertEquals("合同_去水印.pdf", BatchNaming.build("合同.pdf", "_去水印"))
    }

    @Test
    fun `空后缀只保留原名`() {
        assertEquals("合同.pdf", BatchNaming.build("合同.pdf", ""))
        assertEquals("合同.pdf", BatchNaming.build("合同.pdf", "   "))
    }

    @Test
    fun `非法字符被替换`() {
        val name = BatchNaming.build("a/b:c*d?e\"f<g>h|i.pdf", "_x")
        assertFalse(name.contains("/"))
        assertFalse(name.contains(":"))
        assertFalse(name.contains("*"))
        assertTrue(name.endsWith(".pdf"))
    }

    @Test
    fun `重名自动编号`() {
        val taken = setOf("合同_水印.pdf", "合同_水印 (1).pdf")
        assertEquals("合同_水印 (2).pdf", BatchNaming.unique("合同_水印.pdf", taken))
    }

    @Test
    fun `无冲突保持原名`() {
        assertEquals("合同_水印.pdf", BatchNaming.unique("合同_水印.pdf", emptySet()))
    }

    @Test
    fun `过长名字截断并保留扩展名`() {
        val long = "名".repeat(200) + ".pdf"
        val t = BatchNaming.truncate(long, 40)
        assertTrue(t.length <= 40)
        assertTrue(t.endsWith(".pdf"))
    }

    @Test
    fun `每个操作都有默认后缀`() {
        assertEquals("_水印", BatchNaming.defaultSuffix(BatchOp.WATERMARK))
        assertEquals("_去水印", BatchNaming.defaultSuffix(BatchOp.REMOVE_WATERMARK))
        assertEquals("_已解密", BatchNaming.defaultSuffix(BatchOp.DECRYPT))
        assertEquals("_已加密", BatchNaming.defaultSuffix(BatchOp.ENCRYPT))
    }
}