package com.mozunitor.app.core.device

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * 覆盖、改名、删除前的旧版本归档，放在应用私有目录，不进共享根。
 *
 * 共享根与归档同卷时用硬链接，瞬时完成且不额外占空间；拿不到真实路径的根（SAF）
 * 按 1 MiB 分块复制，单文件超过 64 MiB 直接跳过，避免把设备通道的 op 拖到超时。
 * 归档是尽力而为：任何一步失败都只记日志并返回 false，调用方的主操作照常执行。
 * 同一路径在同一天重复归档时只保留最后一个旧版本；按日期目录名清理 30 天前的归档。
 */
class ArchiveStore internal constructor(
    private val root: File,
    private val clock: Clock = Clock.systemDefaultZone(),
) {

    constructor(context: Context) : this(File(context.filesDir, DIRECTORY))

    /**
     * 把 [backend] 中 [path] 指向的文件归档进当天目录。
     * 返回 true 表示归档已落盘；目标不是文件、大小未知或为 0、超过复制上限、归档失败都返回 false。
     */
    suspend fun archive(backend: ShareBackend, path: String): Boolean = withContext(Dispatchers.IO) {
        try {
            backend.checkPath(path)
            if (path.isEmpty() || !backend.isFile(path)) return@withContext false
            val size = backend.size(path)
            if (size == null || size <= 0L) {
                warn("跳过归档：大小未知或为 0 path=$path size=$size")
                return@withContext false
            }
            val day = LocalDate.now(clock)
            val target = File(File(root, day.toString()), path)
            ensureParent(target)
            if (!link(backend.fileFor(path), target)) {
                if (size > COPY_LIMIT) {
                    warn("跳过归档：无法硬链接且超过 64 MiB path=$path size=$size")
                    return@withContext false
                }
                copy(backend, path, size, target)
            }
            pruneIfDue(day)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            warn("归档失败 path=$path", e)
            false
        }
    }

    /** 删除日期目录名早于 30 天的归档；非日期目录与文件不动。 */
    fun prune(nowEpochDay: Long) {
        val days = runCatching { root.listFiles() }.getOrNull() ?: return
        for (dayDir in days) {
            if (!dayDir.isDirectory) continue
            val day = runCatching { LocalDate.parse(dayDir.name).toEpochDay() }.getOrNull() ?: continue
            if (nowEpochDay - day <= RETAIN_DAYS) continue
            runCatching { dayDir.deleteRecursively() }
        }
    }

    private fun ensureParent(target: File) {
        val parent = target.parentFile ?: throw IOException("归档路径无效：$target")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IOException("无法创建归档目录：${parent.path}")
        }
    }

    /**
     * 源与归档同卷时建硬链接：先链到随机临时名，再原子改名到目标。
     * 源拿不到真实路径、不同卷或文件系统不支持硬链接时返回 false，由调用方回退复制。
     */
    private fun link(source: File?, target: File): Boolean {
        if (source == null) return false
        val parent = target.parentFile ?: return false
        val sameStore = runCatching {
            Files.getFileStore(source.toPath()) == Files.getFileStore(parent.toPath())
        }.getOrDefault(false)
        if (!sameStore) return false
        val part = partFile(target)
        return try {
            Files.createLink(part.toPath(), source.toPath())
            Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(part.toPath()) }
            false
        }
    }

    private fun copy(backend: ShareBackend, path: String, size: Long, target: File) {
        val part = partFile(target)
        try {
            FileOutputStream(part).use { output ->
                var offset = 0L
                while (offset < size) {
                    val want = minOf(CHUNK.toLong(), size - offset).toInt()
                    val chunk = backend.readAt(path, offset, want)
                        ?: throw IOException("归档读取失败：$path")
                    if (chunk.isEmpty()) throw IOException("归档读取提前结束：$path")
                    output.write(chunk)
                    offset += chunk.size
                }
            }
            Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            runCatching { Files.deleteIfExists(part.toPath()) }
        }
    }

    private fun partFile(target: File): File =
        File(target.path + TEMP_SUFFIX + "-" + UUID.randomUUID().toString().take(8))

    private fun pruneIfDue(day: LocalDate) {
        val now = clock.millis()
        synchronized(pruneLock) {
            val last = lastPruneAt
            if (last != null && now - last < PRUNE_INTERVAL_MS) return
            lastPruneAt = now
        }
        prune(day.toEpochDay())
    }

    private fun warn(message: String) {
        runCatching { Log.w(TAG, message) }
    }

    private fun warn(message: String, error: Exception) {
        runCatching { Log.w(TAG, message, error) }
    }

    private val pruneLock = Any()

    @Volatile
    private var lastPruneAt: Long? = null

    private companion object {
        const val DIRECTORY = "share-archive"
        const val TEMP_SUFFIX = ".tmp"
        const val CHUNK = 1 shl 20
        const val COPY_LIMIT = 64L * 1024 * 1024
        const val RETAIN_DAYS = 30L
        const val PRUNE_INTERVAL_MS = 60L * 60 * 1000
        const val TAG = "ArchiveStore"
    }
}
