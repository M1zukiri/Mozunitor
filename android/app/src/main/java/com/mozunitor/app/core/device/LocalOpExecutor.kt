package com.mozunitor.app.core.device

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64

internal data class ManifestRow(val path: String, val dir: Boolean, val size: Long, val mtime: Long)

internal data class ManifestPage(val entries: List<JsonObject>, val next: Int)

internal fun pageManifest(
    rows: List<ManifestRow>,
    start: Int,
    limit: Int,
    budget: Int = MANIFEST_PAGE_BUDGET_BYTES,
): ManifestPage {
    val entries = ArrayList<JsonObject>()
    var bytes = 0
    var index = start.coerceIn(0, rows.size)
    while (index < rows.size && entries.size < limit) {
        val row = rows[index]
        val entry = buildJsonObject {
            put("path", row.path)
            put("dir", row.dir)
            put("size", row.size)
            put("mtime_ns", row.mtime)
        }
        val entryBytes = entry.toString().toByteArray().size + 1
        if (entries.isNotEmpty() && bytes + entryBytes > budget) break
        entries += entry
        bytes += entryBytes
        index++
    }
    return ManifestPage(entries, if (index >= rows.size) 0 else index)
}

internal const val MANIFEST_PAGE_BUDGET_BYTES = 384 * 1024

/**
 * 在本地共享根执行 mozf1 子集。错误以 `{ok:false, code, error}` 的 payload 返回，
 * 通道层仍然回 ok=true —— 与桌面端 mozf1 的错误形状一致。
 */
class LocalOpExecutor(
    private val root: File,
    private val nodeId: String,
    private val nodeName: String,
    private val shareId: String = DEFAULT_SHARE_ID,
    private val shareName: String = DEFAULT_SHARE_NAME,
) {

    init {
        if (!root.isDirectory && !root.mkdirs()) {
            throw IOException("无法创建共享根：${root.path}")
        }
    }

    data class OpReply(val payload: JsonObject, val data: ByteArray)

    suspend fun execute(method: String, params: JsonObject): OpReply = try {
        when (method) {
            "hello" -> hello()
            "shares" -> shares()
            "list", "list_dir" -> list(params)
            "stat" -> stat(params)
            "read" -> read(params)
            "write" -> write(params)
            "mkdir" -> mkdir(params)
            "move" -> move(params)
            "delete" -> delete(params)
            "hash", "sha256" -> hash(params)
            "manifest" -> manifest(params)
            "manifest_sig" -> manifestSig(params)
            "manifest_page" -> manifestPage(params)
            "part" -> part(params)
            else -> fail("E_OP", "未知操作")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: PathRejected) {
        fail(e.code, e.message)
    } catch (e: IllegalArgumentException) {
        fail("E_SHAPE", e.message ?: "参数不合法")
    } catch (e: IOException) {
        fail("E_IO", e.message ?: "IO 错误")
    } catch (e: SecurityException) {
        fail("E_IO", e.message ?: "没有访问权限")
    }

    private fun hello(): OpReply = ok {
        put("proto", 1)
        put("fileshare", 1)
        put(
            "node",
            buildJsonObject {
                put("id", nodeId)
                put("name", nodeName)
            },
        )
    }

    private fun shares(): OpReply = ok {
        put(
            "shares",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("id", shareId)
                        put("name", shareName)
                        put("access", "write")
                        put("error", JsonNull)
                    },
                )
            },
        )
    }

    private fun list(params: JsonObject): OpReply {
        val directory = params.path()
        if (!directory.isDirectory) return fail("E_NOTFOUND", "目录不存在")
        val rows = directory.listFiles()
            ?.asSequence()
            ?.filterNot { Files.isSymbolicLink(it.toPath()) }
            ?.take(MAX_LIST)
            ?.map { file ->
                val isDir = file.isDirectory
                Row(
                    name = file.name,
                    dir = isDir,
                    size = if (isDir) 0 else file.length(),
                    mtime = file.lastModified() * NANOS_PER_MILLI,
                )
            }
            ?.sortedWith(compareBy({ !it.dir }, { it.name.lowercase() }))
            ?.toList()
            .orEmpty()
        return ok {
            put(
                "entries",
                buildJsonArray {
                    rows.forEach { row ->
                        add(
                            buildJsonObject {
                                put("name", row.name)
                                put("dir", row.dir)
                                put("size", row.size)
                                put("mtime_ns", row.mtime)
                            },
                        )
                    }
                },
            )
        }
    }

    private fun stat(params: JsonObject): OpReply {
        val target = params.path()
        if (!target.exists()) return fail("E_NOTFOUND", "路径不存在")
        val isDir = target.isDirectory
        return ok {
            put(
                "entry",
                buildJsonObject {
                    put("name", target.name)
                    put("dir", isDir)
                    put("size", if (isDir) 0 else target.length())
                    put("mtime_ns", target.lastModified() * NANOS_PER_MILLI)
                },
            )
        }
    }

    private fun read(params: JsonObject): OpReply {
        val target = params.path()
        if (!target.isFile) return fail("E_NOTFOUND", "文件不存在")
        val offset = params.long("offset").coerceAtLeast(0)
        val requested = params.long("len").let { if (it == 0L) MAX_CHUNK.toLong() else it }
        if (requested !in 1..MAX_CHUNK.toLong()) return fail("E_LIMIT", "读取长度超限")

        val total = target.length()
        val start = offset.coerceAtMost(total)
        val want = minOf(requested, total - start).toInt()
        val data = ByteArray(want)
        RandomAccessFile(target, "r").use { file ->
            file.seek(start)
            var read = 0
            while (read < want) {
                val n = file.read(data, read, want - read)
                if (n <= 0) break
                read += n
            }
        }
        return okWith(data) {
            put("body", data.size)
            put("size", total)
            put("eof", offset + data.size >= total)
        }
    }

    private fun write(params: JsonObject): OpReply {
        val target = params.path()
        val offset = params.long("offset").coerceAtLeast(0)
        val total = params.long("total").coerceAtLeast(0)
        val body = decodeData(params) ?: return fail("E_SHAPE", "data 不是合法 base64")
        if (body.size > MAX_CHUNK) return fail("E_LIMIT", "写入分片超限")
        if (total > 0 && offset + body.size > total) return fail("E_LIMIT", "写入超出声明长度")

        val parent = target.parentFile
        if (parent != null && !parent.isDirectory) return fail("E_NOTFOUND", "目标目录不存在")

        val part = File(target.path + PART_SUFFIX)
        if (offset == 0L) part.outputStream().use { }
        if (!part.isFile) return fail("E_NOTFOUND", "路径不存在")
        RandomAccessFile(part, "rw").use { file ->
            file.seek(offset)
            file.write(body)
        }

        val empty = offset == 0L && total == 0L && body.isEmpty()
        val done = empty || (total > 0 && offset + body.size >= total)
        if (done) {
            Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            touch()
        }
        return ok {
            put("offset", offset + body.size)
            put("done", done)
        }
    }

    private fun mkdir(params: JsonObject): OpReply {
        val target = params.path()
        if (target.exists() && !target.isDirectory) return fail("E_IO", "存在同名文件")
        if (!target.isDirectory && !target.mkdirs()) return fail("E_IO", "创建目录失败")
        touch()
        return ok()
    }

    private fun move(params: JsonObject): OpReply {
        val source = params.path()
        if (!source.exists()) return fail("E_NOTFOUND", "源路径不存在")
        val destination = SharePaths.resolve(root, params.string("to").orEmpty())
        val parent = destination.parentFile
        if (parent != null && !parent.isDirectory) return fail("E_NOTFOUND", "目标目录不存在")
        Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        touch()
        return ok()
    }

    private fun delete(params: JsonObject): OpReply {
        val target = params.path()
        if (target.canonicalPath == root.canonicalPath) return fail("E_TRAVERSAL", "不能删除共享根")
        if (!target.exists()) return fail("E_NOTFOUND", "路径不存在")
        if (!target.delete()) return fail("E_IO", "删除失败（目录可能非空）")
        touch()
        return ok()
    }

    private fun hash(params: JsonObject): OpReply {
        val target = params.path()
        if (!target.isFile) return fail("E_NOTFOUND", "文件不存在")
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        FileInputStream(target).use { input ->
            val buffer = ByteArray(MAX_CHUNK)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
                size += n
            }
        }
        return ok {
            put("sha256", digest.digest().hex())
            put("size", size)
        }
    }

    private fun manifest(params: JsonObject): OpReply {
        val directory = params.path()
        if (!directory.isDirectory) return fail("E_NOTFOUND", "目录不存在")
        val rawLimit = params.long("limit")
        val limit = if (rawLimit == 0L) MANIFEST_LIMIT.toLong() else rawLimit
        if (limit !in 1..MANIFEST_LIMIT.toLong()) return fail("E_LIMIT", "清单条数超限")

        val rows = manifestRows(directory).filterNot { it.dir }
        val page = pageManifest(rows, 0, limit.toInt())
        return ok {
            put("entries", buildJsonArray { page.entries.forEach(::add) })
            put("truncated", page.next != 0)
        }
    }

    private fun manifestSig(params: JsonObject): OpReply {
        val directory = params.path()
        if (!directory.isDirectory) return fail("E_NOTFOUND", "目录不存在")
        val rows = manifestRows(directory)
        return ok {
            put("sig", manifestDigest(rows))
            put("count", rows.size)
        }
    }

    private fun manifestPage(params: JsonObject): OpReply {
        val directory = params.path()
        if (!directory.isDirectory) return fail("E_NOTFOUND", "目录不存在")
        val rawLimit = params.long("limit")
        val limit = if (rawLimit == 0L) PAGE_LIMIT.toLong() else rawLimit
        if (limit !in 1..MANIFEST_LIMIT.toLong()) return fail("E_LIMIT", "清单条数超限")

        val rows = manifestRows(directory)
        val sig = manifestDigest(rows)
        val requestedSig = params.string("sig").orEmpty()
        if (requestedSig.isNotEmpty() && requestedSig != sig) {
            return ok {
                put("reset", true)
                put("sig", sig)
            }
        }

        val cursor = params.long("cursor").coerceAtLeast(0)
        val start = cursor.coerceAtMost(rows.size.toLong()).toInt()
        val page = pageManifest(rows, start, limit.toInt())
        return ok {
            put("entries", buildJsonArray { page.entries.forEach(::add) })
            put("sig", sig)
            put("next", page.next.toLong())
        }
    }

    private fun part(params: JsonObject): OpReply {
        val target = params.path()
        val part = File(target.path + PART_SUFFIX)
        return ok {
            put("offset", if (part.isFile) part.length() else 0L)
        }
    }

    private fun manifestRows(directory: File): List<ManifestRow> {
        val now = System.currentTimeMillis()
        val cached = manifestCache
        if (cached != null &&
            cached.directory == directory &&
            cached.epoch == epoch &&
            now - cached.at <= MANIFEST_TTL_MS
        ) {
            return cached.rows
        }

        val rows = ArrayList<ManifestRow>()
        val realRoot = runCatching { root.toPath().toRealPath() }.getOrNull()
        fun walk(current: File, prefix: String) {
            val children = current.listFiles() ?: return
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue
                if (realRoot != null) {
                    val real = runCatching { child.toPath().toRealPath() }.getOrNull()
                    if (real == null || !real.startsWith(realRoot)) continue
                }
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
        rows.sortBy { it.path }
        manifestCache = ManifestCache(directory, epoch, now, rows)
        return rows
    }

    private fun manifestDigest(rows: List<ManifestRow>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (row in rows) {
            digest.update(row.path.toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
            digest.update(row.size.toString().toByteArray(Charsets.US_ASCII))
            digest.update(0.toByte())
            digest.update(row.mtime.toString().toByteArray(Charsets.US_ASCII))
            digest.update('\n'.code.toByte())
        }
        return digest.digest().hex()
    }

    private fun touch() {
        epoch++
        manifestCache = null
    }

    private fun JsonObject.requireShare() {
        if (string("share") != shareId) throw PathRejected("E_TRAVERSAL", "没有这个共享")
    }

    private fun JsonObject.path(): File {
        requireShare()
        return SharePaths.resolve(root, string("path").orEmpty())
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.long(key: String, default: Long = 0L): Long =
        (this[key] as? JsonPrimitive)?.content?.toLongOrNull() ?: default

    private fun decodeData(params: JsonObject): ByteArray? {
        val raw = params["data"]
        if (raw == null || raw is JsonNull) return EMPTY
        val text = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        if (text.isEmpty()) return EMPTY
        return try {
            Base64.getDecoder().decode(text)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun ok(block: JsonObjectBuilder.() -> Unit = {}): OpReply =
        OpReply(buildJsonObject { put("ok", true); block() }, EMPTY)

    private fun okWith(data: ByteArray, block: JsonObjectBuilder.() -> Unit): OpReply =
        OpReply(buildJsonObject { put("ok", true); block() }, data)

    private fun fail(code: String, message: String): OpReply =
        OpReply(
            buildJsonObject {
                put("ok", false)
                put("code", code)
                put("error", message)
            },
            EMPTY,
        )

    private fun ByteArray.hex(): String = buildString(size * 2) {
        for (byte in this@hex) {
            val value = byte.toInt() and 0xFF
            append(HEX[value ushr 4])
            append(HEX[value and 0x0F])
        }
    }

    private data class Row(val name: String, val dir: Boolean, val size: Long, val mtime: Long)

    private data class ManifestCache(
        val directory: File,
        val epoch: Long,
        val at: Long,
        val rows: List<ManifestRow>,
    )

    @Volatile
    private var epoch = 0L

    @Volatile
    private var manifestCache: ManifestCache? = null

    companion object {
        const val DEFAULT_SHARE_ID = "a10001"
        const val DEFAULT_SHARE_NAME = "本机文件"
        const val MAX_CHUNK = 1024 * 1024
        const val MAX_LIST = 5000
        const val MANIFEST_LIMIT = 20000
        const val PAGE_LIMIT = 2000

        private const val MANIFEST_TTL_MS = 30_000L
        private const val PART_SUFFIX = ".mozu-part"
        private const val SYNC_DIR = ".sync"
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val HEX = "0123456789abcdef"
        private val EMPTY = ByteArray(0)
    }
}
