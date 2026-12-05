package com.mozunitor.app.core.device

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import java.io.IOException
import java.security.MessageDigest

/**
 * 只做字符串解析，便于在 JVM 单测里覆盖。SAF 的树 URI 形如
 * `content://authority/tree/<treeId>/document/<documentId>`。
 */
internal object SafPaths {

    private val DRIVE_PREFIX = Regex("^[A-Za-z]:")
    private const val CONTENT = "content://"
    private const val TREE = "/tree/"
    private const val DOCUMENT = "/document/"

    /**
     * 按 `/` 分段并拒绝空段。与 [SharePaths] 的区别是空段也拒绝：
     * SAF 没有 canonicalFile，不能靠最后一步兜底。
     */
    fun segments(relative: String): List<String> {
        if (relative.contains('\u0000') || relative.contains('\\')) reject("路径不合法")
        if (relative.startsWith("/") || DRIVE_PREFIX.containsMatchIn(relative)) reject("路径不合法")
        if (relative.isEmpty()) return emptyList()
        val parts = relative.split('/')
        for (part in parts) {
            if (part.isEmpty() || part == "." || part == "..") reject("路径不合法")
        }
        return parts
    }

    data class TreeUri(val authority: String, val treeId: String, val documentId: String)

    fun parse(uri: String): TreeUri? {
        if (!uri.startsWith(CONTENT)) return null
        val rest = uri.removePrefix(CONTENT)
        val slash = rest.indexOf('/')
        if (slash <= 0) return null
        val authority = rest.substring(0, slash)
        val path = rest.substring(slash)
        if (!path.startsWith(TREE)) return null
        val afterTree = path.substring(TREE.length)
        val documentAt = afterTree.indexOf(DOCUMENT)
        if (documentAt < 0) {
            if (afterTree.isEmpty()) return null
            return TreeUri(authority, afterTree, "")
        }
        if (documentAt == 0) return null
        return TreeUri(authority, afterTree.substring(0, documentAt), afterTree.substring(documentAt + DOCUMENT.length))
    }

    /** 子文档必须与共享根属于同一 authority、同一棵树。 */
    fun isUnderTree(treeUri: String, documentUri: String): Boolean {
        val tree = parse(treeUri) ?: return false
        val document = parse(documentUri) ?: return false
        return tree.authority == document.authority && tree.treeId == document.treeId
    }

    private fun reject(message: String): Nothing = throw PathRejected(PathRejectedCode, message)

    private const val PathRejectedCode = "E_TRAVERSAL"
}

/**
 * SAF 文档树后端。所有寻址都从选中的树根逐段 `listFiles()` 得到，
 * 每段都复核 URI 仍属于同一棵树；读写用 [android.content.ContentResolver.openFileDescriptor]
 * 按 offset 进行，不整文件读入内存。
 */
/** 覆盖写用的临时名；`.mozu-move-` 前缀便于识别失败后的残留。 */
internal fun temporaryMoveName(target: String, nonce: Long = System.nanoTime()): String =
    "$target$MOVE_MARKER${nonce.toString(36)}"

/** 覆盖替换的中间产物不出现在目录列表与清单里。 */
internal fun isInternalName(name: String): Boolean =
    name.endsWith(PART_SUFFIX) || name.endsWith(BACKUP_SUFFIX) || name.contains(MOVE_MARKER)

/**
 * SAF 覆盖替换的三步：旧目标改名 `.mozu-bak` → 临时件改名目标 → 删备份。
 * 改名阶段失败把备份改回目标名并抛原异常；[discardTemp] 只对可丢的副本调用。
 * 删备份失败时新内容已就位，只保留残留备份，不回滚。
 */
internal object SafAtomicReplace {

    fun <T> commit(
        backup: T?,
        temp: T,
        targetName: String,
        backupName: String,
        rename: (T, String) -> Boolean,
        delete: (T) -> Boolean,
        discardTemp: (T) -> Unit = { delete(it) },
    ) {
        var backedUp = false
        var placed = false
        try {
            if (backup != null) {
                if (!rename(backup, backupName)) throw IOException("覆盖目标失败")
                backedUp = true
            }
            if (!rename(temp, targetName)) throw IOException("无法替换目标文件")
            placed = true
            if (backup != null && !delete(backup)) {
                runCatching { Log.w(TAG, "删除备份失败，保留残留 $backupName") }
            }
        } catch (e: Exception) {
            if (backedUp && backup != null && !placed) {
                runCatching { if (!rename(backup, targetName)) throw IOException("回滚目标失败") }
                    .onFailure { e.addSuppressed(it) }
            }
            if (!placed) {
                runCatching { discardTemp(temp) }.onFailure { e.addSuppressed(it) }
            }
            throw e
        }
    }
}

internal class SafShareBackend(
    private val context: Context,
    private val treeUri: Uri,
) : ShareBackend {

    private val resolver = context.contentResolver
    private val treeDocument: DocumentFile = DocumentFile.fromTreeUri(context, treeUri)
        ?: throw IOException("无法打开所选目录")
    private val treeUriString: String = treeDocument.uri.toString()

    override fun ensureRoot() {
        if (!treeDocument.exists() || !treeDocument.isDirectory) {
            throw IOException("所选目录不存在")
        }
        if (!treeDocument.canRead() || !treeDocument.canWrite()) {
            throw SecurityException("目录权限已失效")
        }
    }

    override fun checkPath(relative: String) {
        SafPaths.segments(relative)
    }

    override fun list(relative: String, limit: Int): List<ShareEntry>? {
        val directory = document(relative) ?: return null
        if (!directory.isDirectory) return null
        val entries = ArrayList<ShareEntry>()
        for (child in directory.listFiles()) {
            if (entries.size >= limit) break
            requireUnderTree(child)
            val name = child.name ?: continue
            if (isInternalName(name)) continue
            val isDir = child.isDirectory
            entries += ShareEntry(
                name = name,
                dir = isDir,
                size = if (isDir) 0 else child.length(),
                mtime = child.lastModified() * NANOS_PER_MILLI,
            )
        }
        return entries
    }

    override fun stat(relative: String): ShareEntry? {
        val document = document(relative) ?: return null
        val isDir = document.isDirectory
        return ShareEntry(
            name = document.name ?: relative.substringAfterLast('/').ifEmpty { "共享根" },
            dir = isDir,
            size = if (isDir) 0 else document.length(),
            mtime = document.lastModified() * NANOS_PER_MILLI,
        )
    }

    override fun readAt(relative: String, offset: Long, len: Int): ByteArray? {
        val document = document(relative) ?: return null
        if (!document.isFile) return null
        ParcelFileDescriptor.AutoCloseInputStream(openDescriptor(document.uri, "r")).use { input ->
            input.channel.position(offset)
            val data = ByteArray(len)
            var read = 0
            while (read < len) {
                val n = input.read(data, read, len - read)
                if (n <= 0) break
                read += n
            }
            return if (read == data.size) data else data.copyOf(read)
        }
    }

    override fun size(relative: String): Long? {
        val document = document(relative) ?: return null
        return if (document.isFile) document.length() else null
    }

    override fun exists(relative: String): Boolean = document(relative) != null

    override fun isDirectory(relative: String): Boolean = document(relative)?.isDirectory == true

    override fun isFile(relative: String): Boolean = document(relative)?.isFile == true

    override fun truncate(relative: String) {
        val existing = document(relative)
        if (existing != null) {
            if (existing.isDirectory) throw IOException("路径不是文件")
            openDescriptor(existing.uri, "rwt").close()
            return
        }
        val (parent, name) = parentAndName(relative)
        val created = parent.createFile(MIME_TYPE, name) ?: throw IOException("无法创建文件")
        requireUnderTree(created)
    }

    override fun writeAt(relative: String, offset: Long, bytes: ByteArray) {
        val document = document(relative) ?: throw IOException("路径不存在")
        if (!document.isFile) throw IOException("路径不是文件")
        ParcelFileDescriptor.AutoCloseOutputStream(openDescriptor(document.uri, "rw")).use { output ->
            output.channel.position(offset)
            output.write(bytes)
        }
    }

    override fun mkdirs(relative: String): Boolean {
        var current = treeDocument
        for (segment in SafPaths.segments(relative)) {
            val existing = current.listFiles().firstOrNull { it.name == segment }
            if (existing != null) {
                requireUnderTree(existing)
                if (!existing.isDirectory) return false
                current = existing
            } else {
                current = current.createDirectory(segment) ?: return false
                requireUnderTree(current)
            }
        }
        return true
    }

    override fun move(from: String, to: String) {
        val source = document(from) ?: throw IOException("源路径不存在")
        val sourceParent = parentDocument(from) ?: throw IOException("源路径不存在")
        val (destinationParent, destinationName) = parentAndName(to)
        val existing = destinationParent.listFiles().firstOrNull { it.name == destinationName }
        if (existing != null) requireUnderTree(existing)

        if (existing != null && !source.isDirectory) {
            replaceFile(source, existing, destinationParent, destinationName)
            return
        }

        val moved = runCatching {
            DocumentsContract.moveDocument(resolver, source.uri, sourceParent.uri, destinationParent.uri)
        }.getOrNull()
        if (moved == null) {
            if (source.isDirectory) throw IOException("移动目录失败")
            replaceFile(source, existing, destinationParent, destinationName)
            return
        }
        val movedDocument = DocumentFile.fromSingleUri(context, moved) ?: throw IOException("移动失败")
        requireUnderTree(movedDocument)
        if (existing != null) {
            SafAtomicReplace.commit(
                backup = existing,
                temp = movedDocument,
                targetName = destinationName,
                backupName = destinationName + BACKUP_SUFFIX,
                rename = { document, name -> document.renameTo(name) },
                delete = { document -> document.delete() },
                discardTemp = {},
            )
        } else if (movedDocument.name != destinationName && !movedDocument.renameTo(destinationName)) {
            if (movedDocument.isDirectory) throw IOException("重命名失败")
            copyAndDelete(movedDocument, destinationParent, destinationName)
        }
    }

    /** 覆盖已有文件：临时件 → 旧目标改名 `.mozu-bak` → 临时件改名目标 → 删备份。 */
    private fun replaceFile(
        source: DocumentFile,
        existing: DocumentFile?,
        destinationParent: DocumentFile,
        destinationName: String,
    ) {
        val temp = copyInto(source, destinationParent, temporaryMoveName(destinationName))
        SafAtomicReplace.commit(
            backup = existing,
            temp = temp,
            targetName = destinationName,
            backupName = destinationName + BACKUP_SUFFIX,
            rename = { document, name -> document.renameTo(name) },
            delete = { document -> document.delete() },
        )
        if (!source.delete()) throw IOException("删除源文件失败")
    }

    override fun delete(relative: String): Boolean {
        val document = document(relative) ?: return false
        if (document.isDirectory && document.listFiles().isNotEmpty()) return false
        return document.delete()
    }

    override fun hash(relative: String): Pair<String, Long>? {
        val document = document(relative) ?: return null
        if (!document.isFile) return null
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        val input = resolver.openInputStream(document.uri) ?: throw IOException("无法读取文件")
        input.use {
            val buffer = ByteArray(LocalOpExecutor.MAX_CHUNK)
            while (true) {
                val n = it.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
                size += n
            }
        }
        return digest.digest().hex() to size
    }

    override fun walk(relative: String): List<ManifestRow> {
        val directory = document(relative) ?: return emptyList()
        if (!directory.isDirectory) return emptyList()
        val rows = ArrayList<ManifestRow>()
        fun walk(current: DocumentFile, prefix: String) {
            for (child in current.listFiles()) {
                requireUnderTree(child)
                val name = child.name ?: continue
                if (isInternalName(name)) continue
                val path = if (prefix.isEmpty()) name else "$prefix/$name"
                if (child.isDirectory) {
                    if (name == SYNC_DIR) continue
                    rows += ManifestRow(path, true, 0, 0)
                    walk(child, path)
                } else {
                    rows += ManifestRow(path, false, child.length(), child.lastModified() * NANOS_PER_MILLI)
                }
            }
        }
        walk(directory, "")
        return rows
    }

    private fun document(relative: String): DocumentFile? {
        var current = treeDocument
        for (segment in SafPaths.segments(relative)) {
            if (!current.isDirectory) return null
            val next = current.listFiles().firstOrNull { it.name == segment } ?: return null
            requireUnderTree(next)
            current = next
        }
        return current
    }

    private fun parentDocument(relative: String): DocumentFile? {
        val parent = relative.substringBeforeLast('/', "")
        return document(parent)
    }

    private fun parentAndName(relative: String): Pair<DocumentFile, String> {
        val segments = SafPaths.segments(relative)
        if (segments.isEmpty()) throw PathRejected("E_TRAVERSAL", "不能操作共享根")
        var current = treeDocument
        for (index in 0 until segments.size - 1) {
            val segment = segments[index]
            val next = current.listFiles().firstOrNull { it.name == segment }
                ?: throw IOException("目标目录不存在")
            requireUnderTree(next)
            if (!next.isDirectory) throw IOException("目标目录不存在")
            current = next
        }
        return current to segments.last()
    }

    private fun copyInto(source: DocumentFile, parent: DocumentFile, name: String): DocumentFile {
        val target = parent.createFile(MIME_TYPE, name) ?: throw IOException("无法创建目标文件")
        requireUnderTree(target)
        val input = resolver.openInputStream(source.uri) ?: throw IOException("无法读取源文件")
        input.use { sourceStream ->
            val output = resolver.openOutputStream(target.uri) ?: throw IOException("无法写入目标文件")
            output.use { targetStream -> sourceStream.copyTo(targetStream, LocalOpExecutor.MAX_CHUNK) }
        }
        return target
    }

    private fun copyAndDelete(source: DocumentFile, parent: DocumentFile, name: String) {
        copyInto(source, parent, name)
        if (!source.delete()) throw IOException("删除源文件失败")
    }

    private fun requireUnderTree(document: DocumentFile) {
        if (!SafPaths.isUnderTree(treeUriString, document.uri.toString())) {
            throw PathRejected("E_TRAVERSAL", "路径越界")
        }
    }

    private fun openDescriptor(uri: Uri, mode: String): ParcelFileDescriptor =
        resolver.openFileDescriptor(uri, mode) ?: throw IOException("无法打开文件")

    companion object {
        private const val MIME_TYPE = "application/octet-stream"
    }
}

private const val TAG = "SafShareBackend"
private const val BACKUP_SUFFIX = ".mozu-bak"
private const val MOVE_MARKER = ".mozu-move-"
