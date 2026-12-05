package com.mozunitor.app.core.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class SafAtomicReplaceTest {

    @Test
    fun `替换成功后目标只剩新内容`() {
        val tree = FakeTree(mapOf("target.txt" to "old", "tmp" to "new"))

        tree.commit()

        assertEquals(mapOf("target.txt" to "new"), tree.files)
    }

    @Test
    fun `没有旧目标时直接改名`() {
        val tree = FakeTree(mapOf("tmp" to "new"))

        tree.commit(backup = null)

        assertEquals(mapOf("target.txt" to "new"), tree.files)
    }

    @Test
    fun `临时件改名失败回滚旧目标`() {
        val tree = FakeTree(mapOf("target.txt" to "old", "tmp" to "new"))
        tree.renameFails = { name, _ -> name == "tmp" }

        assertThrows(IOException::class.java) { tree.commit() }

        assertEquals(mapOf("target.txt" to "old"), tree.files)
    }

    @Test
    fun `旧目标改名备份失败不丢旧内容`() {
        val tree = FakeTree(mapOf("target.txt" to "old", "tmp" to "new"))
        tree.renameFails = { name, to -> name == "target.txt" && to == "target.txt.mozu-bak" }

        assertThrows(IOException::class.java) { tree.commit() }

        assertEquals(mapOf("target.txt" to "old"), tree.files)
    }

    @Test
    fun `删除备份失败回滚旧目标`() {
        val tree = FakeTree(mapOf("target.txt" to "old", "tmp" to "new"))
        tree.deleteFails = { name -> name == "target.txt.mozu-bak" }

        assertThrows(IOException::class.java) { tree.commit() }

        assertEquals(mapOf("target.txt" to "old"), tree.files)
    }

    @Test
    fun `改名失败时不删源数据`() {
        val tree = FakeTree(mapOf("target.txt" to "old", "moved.txt" to "new"))
        tree.renameFails = { name, _ -> name == "moved.txt" }

        assertThrows(IOException::class.java) {
            tree.commit(
                backup = "target.txt",
                temp = "moved.txt",
                targetName = "target.txt",
                backupName = "target.txt.mozu-bak",
                discardTemp = false,
            )
        }

        assertEquals(mapOf("target.txt" to "old", "moved.txt" to "new"), tree.files)
    }

    private class Handle(var path: String)

    private class FakeTree(contents: Map<String, String>) {

        val files = LinkedHashMap(contents)

        private val handles = HashMap<String, Handle>()

        var renameFails: (String, String) -> Boolean = { _, _ -> false }

        var deleteFails: (String) -> Boolean = { false }

        fun commit(
            backup: String? = "target.txt",
            temp: String = "tmp",
            targetName: String = "target.txt",
            backupName: String = "target.txt.mozu-bak",
            discardTemp: Boolean = true,
        ) {
            SafAtomicReplace.commit(
                backup = backup?.let(::handle),
                temp = handle(temp),
                targetName = targetName,
                backupName = backupName,
                rename = ::rename,
                delete = ::delete,
                discardTemp = if (discardTemp) {
                    { item -> delete(item) }
                } else {
                    { _ -> }
                },
            )
        }

        private fun handle(path: String): Handle = handles.getOrPut(path) { Handle(path) }

        private fun rename(handle: Handle, to: String): Boolean {
            if (renameFails(handle.path, to)) return false
            val content = files.remove(handle.path) ?: return false
            files[to] = content
            handle.path = to
            return true
        }

        private fun delete(handle: Handle): Boolean {
            if (deleteFails(handle.path)) return false
            return files.remove(handle.path) != null
        }
    }
}
