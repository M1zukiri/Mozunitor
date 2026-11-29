package com.mozunitor.app.core.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareRootStoreTest {

    private val tree = "content://provider/tree/primary%3ADownload/document/primary%3ADownload%2Fmozu"

    @Test
    fun `没有选择时使用默认根`() {
        assertEquals(ShareRootCheck.DEFAULT, checkShareRoot(null, false, false, false))
    }

    @Test
    fun `存储值解析失败时清除选择`() {
        assertEquals(ShareRootCheck.CLEAR, checkShareRoot("not a uri", false, false, false))
    }

    @Test
    fun `持久化授权不存在时清除选择`() {
        assertEquals(ShareRootCheck.CLEAR, checkShareRoot(tree, true, false, false))
    }

    @Test
    fun `provider 查询失败但授权仍在时保留选择`() {
        assertEquals(ShareRootCheck.KEEP_FALLBACK, checkShareRoot(tree, true, true, false))
    }

    @Test
    fun `授权与目录都可用时使用 SAF`() {
        assertEquals(ShareRootCheck.USE_SAF, checkShareRoot(tree, true, true, true))
    }

    @Test
    fun `根指纹：内部存储固定且 SAF 取 treeUri 哈希前 16 位`() {
        assertEquals("internal", rootIdFor(null))
        assertEquals("internal", rootIdFor(""))
        assertEquals("24d5d48ff98da2c1", rootIdFor(tree))
        assertEquals(16, rootIdFor(tree).length)
    }

    @Test
    fun `切根方式只认 carry 与 fresh`() {
        assertEquals(RootMode.CARRY, RootMode.fromWire("carry"))
        assertEquals(RootMode.FRESH, RootMode.fromWire(" FRESH "))
        assertEquals(null, RootMode.fromWire(null))
        assertEquals(null, RootMode.fromWire(""))
        assertEquals(null, RootMode.fromWire("other"))
    }

    @Test
    fun `临时名带前缀且按 nonce 区分`() {
        val first = temporaryMoveName("report.bin", 1L)
        val second = temporaryMoveName("report.bin", 2L)
        assertTrue(first.startsWith("report.bin.mozu-move-"))
        assertTrue(first.endsWith("1"))
        assertNotEquals(first, second)
        assertEquals(temporaryMoveName("report.bin", 7L), temporaryMoveName("report.bin", 7L))
    }
}
