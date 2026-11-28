package com.mozunitor.app.core.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafPathsTest {

    private val tree =
        "content://com.android.externalstorage.documents/tree/primary%3ADownload"
    private val document =
        "$tree/document/primary%3ADownload%2Fmozu-share"

    @Test
    fun `空路径是共享根`() {
        assertEquals(emptyList<String>(), SafPaths.segments(""))
    }

    @Test
    fun `普通路径按斜杠分段`() {
        assertEquals(listOf("a", "b.txt"), SafPaths.segments("a/b.txt"))
        assertEquals(listOf("a b", "c"), SafPaths.segments("a b/c"))
    }

    @Test
    fun `非法段被拒绝`() {
        val invalid = listOf(
            "..",
            "../x",
            "a/../b",
            "a/./b",
            "a//b",
            "/abs",
            "C:/temp/x",
            "a\\b",
            "nul\u0000byte",
        )
        for (path in invalid) {
            val rejected = runCatching { SafPaths.segments(path) }.exceptionOrNull()
            assertTrue("应拒绝：$path", rejected is PathRejected)
            assertEquals("E_TRAVERSAL", (rejected as PathRejected).code)
        }
    }

    @Test
    fun `解析树与文档 URI`() {
        val parsed = SafPaths.parse(document)!!
        assertEquals("com.android.externalstorage.documents", parsed.authority)
        assertEquals("primary%3ADownload", parsed.treeId)
        assertEquals("primary%3ADownload%2Fmozu-share", parsed.documentId)
    }

    @Test
    fun `只有树的 URI 也合法`() {
        val parsed = SafPaths.parse(tree)!!
        assertEquals("primary%3ADownload", parsed.treeId)
        assertEquals("", parsed.documentId)
    }

    @Test
    fun `非 content URI 解析为 null`() {
        assertNull(SafPaths.parse("file:///sdcard/Download"))
        assertNull(SafPaths.parse("content://authority/document/primary%3ADownload"))
        assertNull(SafPaths.parse("content://authority/tree/"))
        assertNull(SafPaths.parse("content://authority/tree//document/x"))
    }

    @Test
    fun `同树的子文档在范围内`() {
        assertTrue(SafPaths.isUnderTree(tree, document))
        assertTrue(SafPaths.isUnderTree(document, "$document/document/child"))
    }

    @Test
    fun `跨树或跨 authority 被拒绝`() {
        val otherTree =
            "content://com.android.externalstorage.documents/tree/primary%3ADocuments/document/primary%3ADocuments%2Fx"
        val otherAuthority =
            "content://com.example.other/tree/primary%3ADownload/document/primary%3ADownload%2Fx"

        assertFalse(SafPaths.isUnderTree(tree, otherTree))
        assertFalse(SafPaths.isUnderTree(tree, otherAuthority))
        assertFalse(SafPaths.isUnderTree(tree, "file:///sdcard/Download/x"))
    }
}
