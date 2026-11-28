package com.mozunitor.app.core.device

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** 一条删除记忆；[path] 相对共享根，[at] 为删除发生的纪元秒。 */
data class TombstoneRow(val path: String, val at: Long, val size: Long)

/** 一页删除记忆；[next] 为 0 表示没有下一页，[total] 是过滤后的总数。 */
data class TombstonePage(val entries: List<TombstoneRow>, val next: Int, val total: Int)

/**
 * 设备端的删除记忆与清单快照，存放在应用私有目录（生产是 `filesDir/bridge-state`）。
 *
 * 快照按清单目录记录上一轮的文件与大小；下一轮重算同一目录时，消失的路径记为墓碑。
 * 消失比例过大说明后端可能整体不可读，此时既不写墓碑也不更新快照。
 * 读取失败、文件损坏一律当空；写入走临时文件 + 替换。
 */
class TombstoneStore(
    private val directory: File,
    private val maxRows: Int = MAX_ROWS,
    private val retentionSeconds: Long = RETENTION_SECONDS,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
) {

    private val mutex = Mutex()
    private val tombstonesFile = File(directory, TOMBSTONES)
    private val snapshotFile = File(directory, SNAPSHOT)

    /** 分页读取 [since] 之后（含）的删除记忆，按路径小写字典序。 */
    suspend fun page(since: Double, cursor: Int, limit: Int): TombstonePage = mutex.withLock {
        require(limit > 0) { "limit 必须为正" }
        val rows = loadTombstones()
            .filter { it.at.toDouble() >= since }
            .sortedBy { it.path.lowercase() }
        val total = rows.size
        val start = cursor.coerceIn(0, total)
        val end = minOf(start + limit, total)
        TombstonePage(rows.subList(start, end), if (end >= total) 0 else end, total)
    }

    /** 记一条删除记忆；同一路径保留较新的一次。 */
    suspend fun record(path: String, at: Long, size: Long) = mutex.withLock {
        val clean = normalize(path) ?: return@withLock
        if (at <= 0) return@withLock
        val rows = loadTombstones().associateBy { it.path }.toMutableMap()
        rows[clean] = TombstoneRow(clean, at, size.coerceAtLeast(0))
        runCatching { writeTombstones(rows.values.toList()) }
    }

    /**
     * 清单重算后调用：[directory] 是清单请求的目录（相对共享根，空串是根），
     * [files] 是本次遍历到的文件与大小（相对 [directory]）。
     *
     * 快照按目录分开比较，消失的路径记为墓碑并把该目录的快照更新为本次集合；
     * 墓碑恒为共享根相对路径（[directory] 作前缀），与 `delete` 记下的路径同一域。
     * 消失条数超过 `max(20, 上轮总数 / 2)` 时判为后端整体不可读，两者都不动。
     */
    suspend fun observeManifest(directory: String, files: Map<String, Long>) = mutex.withLock {
        val key = normalizeDirectory(directory) ?: return@withLock
        val snapshot = loadSnapshot().toMutableMap()
        val previous = snapshot[key].orEmpty()
        val gone = previous.filterKeys { it !in files }
        if (gone.size > maxOf(20, previous.size / 2)) return@withLock
        if (gone.isNotEmpty()) {
            val now = clock()
            val rows = loadTombstones().associateBy { it.path }.toMutableMap()
            for ((path, size) in gone) {
                val full = if (key.isEmpty()) path else "$key/$path"
                rows[full] = TombstoneRow(full, now, size)
            }
            runCatching { writeTombstones(rows.values.toList()) }
        }
        if (files == previous) return@withLock
        if (files.isEmpty()) snapshot.remove(key) else snapshot[key] = files
        runCatching { writeSnapshot(snapshot) }
    }

    /** 切根或共享根失效后清空：旧根的路径不适用于新根。 */
    suspend fun reset() = mutex.withLock {
        runCatching {
            tombstonesFile.delete()
            snapshotFile.delete()
            File(directory, tombstonesFile.name + TEMP_SUFFIX).delete()
            File(directory, snapshotFile.name + TEMP_SUFFIX).delete()
        }
    }

    private fun loadTombstones(): List<TombstoneRow> {
        val document = readDocument(tombstonesFile) ?: return emptyList()
        val array = document["rows"] as? JsonArray ?: return emptyList()
        val cutoff = clock() - retentionSeconds
        val best = LinkedHashMap<String, TombstoneRow>()
        for (element in array) {
            val row = element as? JsonObject ?: continue
            val path = normalize(row.string("path")) ?: continue
            val at = row.long("at")
            val size = row.long("size")
            if (at <= 0 || at < cutoff) continue
            val previous = best[path]
            if (previous == null || at >= previous.at) {
                best[path] = TombstoneRow(path, at, size)
            }
        }
        return best.values.toList()
    }

    private fun loadSnapshot(): Map<String, Map<String, Long>> {
        val document = readDocument(snapshotFile) ?: return emptyMap()
        val roots = document["roots"] as? JsonObject ?: return emptyMap()
        val snapshot = LinkedHashMap<String, Map<String, Long>>()
        for ((directory, value) in roots) {
            val key = normalizeDirectory(directory) ?: continue
            val array = value as? JsonArray ?: continue
            val rows = LinkedHashMap<String, Long>()
            for (element in array) {
                val row = element as? JsonObject ?: continue
                val path = normalize(row.string("path")) ?: continue
                rows[path] = row.long("size")
            }
            snapshot[key] = rows
        }
        return snapshot
    }

    private fun writeTombstones(rows: List<TombstoneRow>) {
        val cutoff = clock() - retentionSeconds
        val retained = rows.filter { it.at >= cutoff }
        val kept = if (retained.size > maxRows) {
            retained.sortedByDescending { it.at }.take(maxRows)
        } else {
            retained
        }
        val document = buildJsonObject {
            put("version", VERSION)
            put(
                "rows",
                buildJsonArray {
                    kept.sortedBy { it.path }.forEach { row ->
                        add(
                            buildJsonObject {
                                put("path", row.path)
                                put("at", row.at)
                                put("size", row.size)
                            },
                        )
                    }
                },
            )
        }
        writeAtomic(tombstonesFile, document.toString())
    }

    private fun writeSnapshot(roots: Map<String, Map<String, Long>>) {
        val document = buildJsonObject {
            put("version", VERSION)
            put(
                "roots",
                buildJsonObject {
                    roots.toSortedMap().forEach { (directory, files) ->
                        put(
                            directory,
                            buildJsonArray {
                                files.toSortedMap().forEach { (path, size) ->
                                    add(
                                        buildJsonObject {
                                            put("path", path)
                                            put("size", size)
                                        },
                                    )
                                }
                            },
                        )
                    }
                },
            )
        }
        writeAtomic(snapshotFile, document.toString())
    }

    private fun writeAtomic(file: File, text: String) {
        directory.mkdirs()
        val temp = File(directory, file.name + TEMP_SUFFIX)
        temp.writeText(text, Charsets.UTF_8)
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun readDocument(file: File): JsonObject? = runCatching {
        if (!file.isFile) return null
        Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
    }.getOrNull()

    private fun normalize(raw: String?): String? {
        val path = raw?.replace('\\', '/')?.trim('/') ?: return null
        if (path.isEmpty()) return null
        if (path.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        return path
    }

    private fun normalizeDirectory(raw: String): String? {
        val path = raw.replace('\\', '/').trim('/')
        if (path.isEmpty()) return ""
        if (path.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        return path
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.long(key: String): Long =
        (this[key] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L

    companion object {
        const val DEFAULT_LIMIT = 2000
        const val PAGE_MAX = 5000
        const val MAX_ROWS = 200_000
        const val RETENTION_SECONDS = 30L * 24 * 60 * 60

        private const val VERSION = 1
        private const val TOMBSTONES = "tombstones.json"
        private const val SNAPSHOT = "snapshot.json"
        private const val TEMP_SUFFIX = ".tmp"
    }
}
