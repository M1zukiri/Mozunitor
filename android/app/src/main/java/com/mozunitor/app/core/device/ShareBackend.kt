package com.mozunitor.app.core.device

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** 目录列表中的一项；[name] 是相对父目录的名字。 */
data class ShareEntry(
    val name: String,
    val dir: Boolean,
    val size: Long,
    val mtime: Long,
)

/** 清单中的一项；[path] 是相对共享根的路径。 */
data class ManifestRow(
    val path: String,
    val dir: Boolean,
    val size: Long,
    val mtime: Long,
)

/**
 * 共享根的存储后端。所有路径都是相对共享根的 mozf1 路径，实现负责按自己的
 * 语义解析并校验（[FileShareBackend] 走 [SharePaths]，[SafShareBackend] 走 SAF 文档树）。
 *
 * 读与写都按 offset 分片，不允许把整个文件读进内存。
 */
interface ShareBackend {

    /** 创建或确认共享根可用；不可用时抛 [IOException] / [SecurityException]。 */
    fun ensureRoot()

    /** 只校验路径是否合法，不要求目标存在。 */
    fun checkPath(relative: String)

    /** 目录项；不是目录时返回 null。 */
    fun list(relative: String, limit: Int): List<ShareEntry>?

    fun stat(relative: String): ShareEntry?

    /** 最多读取 [len] 字节；不是文件时返回 null。 */
    fun readAt(relative: String, offset: Long, len: Int): ByteArray?

    fun size(relative: String): Long?

    fun exists(relative: String): Boolean

    fun isDirectory(relative: String): Boolean

    fun isFile(relative: String): Boolean

    /** 创建空文件或截断已有文件。 */
    fun truncate(relative: String)

    fun writeAt(relative: String, offset: Long, bytes: ByteArray)

    fun mkdirs(relative: String): Boolean

    fun move(from: String, to: String)

    fun delete(relative: String): Boolean

    fun hash(relative: String): Pair<String, Long>?

    /** 递归清单；不是目录时返回空。 */
    fun walk(relative: String): List<ManifestRow>

    /** 共享根落在真实文件系统上时返回对应文件；SAF 根拿不到真实路径，返回 null。 */
    fun fileFor(relative: String): File? = null
}

/** 应用私有目录里的共享根，保持 PR-113 之前的全部文件语义。 */
internal class FileShareBackend(private val root: File) : ShareBackend {

    override fun ensureRoot() {
        if (!root.isDirectory && !root.mkdirs()) {
            throw IOException("无法创建共享根：${root.path}")
        }
    }

    override fun checkPath(relative: String) {
        SharePaths.resolve(root, relative)
    }

    private fun resolve(relative: String): File = SharePaths.resolve(root, relative)

    override fun fileFor(relative: String): File = resolve(relative)

    override fun list(relative: String, limit: Int): List<ShareEntry>? {
        val directory = resolve(relative)
        if (!directory.isDirectory) return null
        return directory.listFiles()
            ?.asSequence()
            ?.filterNot { Files.isSymbolicLink(it.toPath()) }
            ?.take(limit)
            ?.map { file ->
                val isDir = file.isDirectory
                ShareEntry(
                    name = file.name,
                    dir = isDir,
                    size = if (isDir) 0 else file.length(),
                    mtime = file.lastModified() * NANOS_PER_MILLI,
                )
            }
            ?.toList()
    }

    override fun stat(relative: String): ShareEntry? {
        val file = resolve(relative)
        if (!file.exists()) return null
        val isDir = file.isDirectory
        return ShareEntry(
            name = file.name,
            dir = isDir,
            size = if (isDir) 0 else file.length(),
            mtime = file.lastModified() * NANOS_PER_MILLI,
        )
    }

    override fun readAt(relative: String, offset: Long, len: Int): ByteArray? {
        val file = resolve(relative)
        if (!file.isFile) return null
        val data = ByteArray(len)
        var read = 0
        RandomAccessFile(file, "r").use { input ->
            input.seek(offset)
            while (read < len) {
                val n = input.read(data, read, len - read)
                if (n <= 0) break
                read += n
            }
        }
        return if (read == data.size) data else data.copyOf(read)
    }

    override fun size(relative: String): Long? {
        val file = resolve(relative)
        return if (file.isFile) file.length() else null
    }

    override fun exists(relative: String): Boolean = resolve(relative).exists()

    override fun isDirectory(relative: String): Boolean = resolve(relative).isDirectory

    override fun isFile(relative: String): Boolean = resolve(relative).isFile

    override fun truncate(relative: String) {
        FileOutputStream(resolve(relative), false).use { }
    }

    override fun writeAt(relative: String, offset: Long, bytes: ByteArray) {
        RandomAccessFile(resolve(relative), "rw").use { output ->
            output.seek(offset)
            output.write(bytes)
        }
    }

    override fun mkdirs(relative: String): Boolean {
        val file = resolve(relative)
        if (file.isDirectory) return true
        if (file.exists()) return false
        return file.mkdirs()
    }

    override fun move(from: String, to: String) {
        Files.move(resolve(from).toPath(), resolve(to).toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    override fun delete(relative: String): Boolean {
        val file = resolve(relative)
        if (file.isDirectory && file.listFiles()?.isNotEmpty() == true) return false
        return try {
            Files.deleteIfExists(file.toPath())
        } catch (e: DirectoryNotEmptyException) {
            false
        }
    }

    override fun hash(relative: String): Pair<String, Long>? {
        val file = resolve(relative)
        if (!file.isFile) return null
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        FileInputStream(file).use { input ->
            val buffer = ByteArray(LocalOpExecutor.MAX_CHUNK)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
                size += n
            }
        }
        return digest.digest().hex() to size
    }

    override fun walk(relative: String): List<ManifestRow> {
        val directory = resolve(relative)
        if (!directory.isDirectory) return emptyList()
        val rows = ArrayList<ManifestRow>()
        val realRoot = runCatching { root.toPath().toRealPath() }.getOrNull()
        fun walk(current: File, prefix: String) {
            val children = current.listFiles() ?: return
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue
                if (realRoot != null && !inside(realRoot, child)) continue
                val path = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isDirectory) {
                    if (child.name == SYNC_DIR) continue
                    rows += ManifestRow(path, true, 0, 0)
                    walk(child, path)
                } else {
                    if (child.name.endsWith(PART_SUFFIX)) continue
                    rows += ManifestRow(path, false, child.length(), child.lastModified() * NANOS_PER_MILLI)
                }
            }
        }
        walk(directory, "")
        return rows
    }

    private fun inside(realRoot: Path, child: File): Boolean {
        val real = runCatching { child.toPath().toRealPath() }.getOrNull() ?: return false
        return real.startsWith(realRoot)
    }
}

internal const val PART_SUFFIX = ".mozu-part"
internal const val SYNC_DIR = ".sync"
internal const val NANOS_PER_MILLI = 1_000_000L

internal fun ByteArray.hex(): String = buildString(size * 2) {
    for (byte in this@hex) {
        val value = byte.toInt() and 0xFF
        append("0123456789abcdef"[value ushr 4])
        append("0123456789abcdef"[value and 0x0F])
    }
}
