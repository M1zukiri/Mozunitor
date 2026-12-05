package com.mozunitor.app.core.device

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafInternalNameTest {

    @Test
    fun `三种替换残留都被识别`() {
        assertTrue(isInternalName("报告.docx.mozu-part"))
        assertTrue(isInternalName("报告.docx.mozu-bak"))
        assertTrue(isInternalName("报告.docx.mozu-move-1x2y3z"))
        assertTrue(isInternalName("a.mozu-move-"))
    }

    @Test
    fun `普通文件与相似后缀不误判`() {
        assertFalse(isInternalName("报告.docx"))
        assertFalse(isInternalName("mozu-part"))
        assertFalse(isInternalName("mozu-bak.txt"))
        assertFalse(isInternalName(".sync"))
        assertFalse(isInternalName("dir"))
    }
}
