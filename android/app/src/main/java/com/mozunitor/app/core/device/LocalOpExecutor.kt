package com.mozunitor.app.core.device

import android.system.ErrnoException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.security.MessageDigest
import java.util.Base64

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

/** rename/delete 步骤的占用：桌面端据此退避重试，写入空间的错误不走这里。 */
internal fun isBusyError(error: Throwable, renameOrDelete: Boolean = false): Boolean {
    var current: Throwable? = error
    repeat(MAX_CAUSE_DEPTH) {
        val cause = current ?: return false
        when (cause) {
            is SecurityException -> return true
            is ErrnoException -> return isBusyErrno(cause.errno)
            is FileSystemException -> {
                if (renameOrDelete && cause is AccessDeniedException) return true
                if (cause.reason?.contains("busy", ignoreCase = true) == true) return true
            }
        }
        val message = cause.message
        if (message != null &&
            (message.contains("Device or resource busy", ignoreCase = true) ||
                message.contains("Text file busy", ignoreCase = true))
        ) {
            return true
        }
        current = cause.cause
    }
    return false
}

internal fun isBusyErrno(errno: Int): Boolean = errno == EACCES || errno == EBUSY || errno == ETXTBSY

private const val MAX_CAUSE_DEPTH = 8
private const val EACCES = 13
private const val EBUSY = 16
private const val ETXTBSY = 26

/**
 * 在本地共享根执行 mozf1 子集。错误以 `{ok:false, code, error}` 的 payload 返回，
 * 通道层仍然回 ok=true —— 与桌面端 mozf1 的错误形状一致。
 *
 * 文件系统语义集中在 [ShareBackend]：应用私有目录与 SAF 文档树各有一个实现，
 * 本类只负责协议形状、分片、缓存与错误码。
 */
class LocalOpExecutor(
    private val backend: ShareBackend,
    private val nodeId: String,
    private val nodeName: String,
    private val shareId: String = DEFAULT_SHARE_ID,
    private val shareName: String = DEFAULT_SHARE_NAME,
    private val tombstones: TombstoneStore? = null,
    private val archive: ArchiveStore? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    /** 兼容应用私有目录的调用点与既有测试。 */
    constructor(
        root: File,
        nodeId: String,
        nodeName: String,
        tombstones: TombstoneStore? = null,
        archive: ArchiveStore? = null,
    ) : this(FileShareBackend(root), nodeId, nodeName, tombstones = tombstones, archive = archive)

    init {
        backend.ensureRoot()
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
            "tombstones" -> tombstones(params)
            else -> fail("E_OP", "未知操作")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: BusyFailure) {
        fail("E_BUSY", "目标被占用")
    } catch (e: PathRejected) {
        fail(e.code, e.message)
    } catch (e: IllegalArgumentException) {
        fail("E_SHAPE", e.message ?: "参数不合法")
    } catch (e: java.io.IOException) {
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
        val rows = backend.list(directory, MAX_LIST)
            ?.sortedWith(compareBy({ !it.dir }, { it.name.lowercase() }))
            ?: return fail("E_NOTFOUND", "目录不存在")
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
        val entry = backend.stat(params.path()) ?: return fail("E_NOTFOUND", "路径不存在")
        return ok {
            put(
                "entry",
                buildJsonObject {
                    put("name", entry.name)
                    put("dir", entry.dir)
                    put("size", entry.size)
                    put("mtime_ns", entry.mtime)
                },
            )
        }
    }

    private fun read(params: JsonObject): OpReply {
        val path = params.path()
        val total = backend.size(path) ?: return fail("E_NOTFOUND", "文件不存在")
        val offset = params.long("offset").coerceAtLeast(0)
        val requested = params.long("len").let { if (it == 0L) MAX_CHUNK.toLong() else it }
        if (requested !in 1..MAX_CHUNK.toLong()) return fail("E_LIMIT", "读取长度超限")

        val start = offset.coerceAtMost(total)
        val want = minOf(requested, total - start).toInt()
        val data = if (want == 0) EMPTY else backend.readAt(path, start, want)
            ?: return fail("E_NOTFOUND", "文件不存在")
        return okWith(data) {
            put("body", data.size)
            put("size", total)
            put("eof", offset + data.size >= total)
        }
    }

    private suspend fun write(params: JsonObject): OpReply {
        val path = params.path()
        val offset = params.long("offset").coerceAtLeast(0)
        val total = params.long("total").coerceAtLeast(0)
        val body = decodeData(params) ?: return fail("E_SHAPE", "data 不是合法 base64")
        if (body.size > MAX_CHUNK) return fail("E_LIMIT", "写入分片超限")
        if (total > 0 && offset + body.size > total) return fail("E_LIMIT", "写入超出声明长度")

        if (!backend.isDirectory(parentOf(path))) return fail("E_NOTFOUND", "目标目录不存在")
        if (offset == 0L && backend.isFile(path)) archiveBefore(path)

        val part = path + PART_SUFFIX
        if (offset == 0L) backend.truncate(part)
        if (!backend.isFile(part)) return fail("E_NOTFOUND", "路径不存在")
        backend.writeAt(part, offset, body)

        val empty = offset == 0L && total == 0L && body.isEmpty()
        val done = empty || (total > 0 && offset + body.size >= total)
        if (done) {
            busyGuarded(renameOrDelete = true) { backend.move(part, path) }
            touch()
        }
        return ok {
            put("offset", offset + body.size)
            put("done", done)
        }
    }

    private fun mkdir(params: JsonObject): OpReply {
        val path = params.path()
        if (backend.exists(path) && !backend.isDirectory(path)) return fail("E_IO", "存在同名文件")
        if (!backend.isDirectory(path) && !backend.mkdirs(path)) return fail("E_IO", "创建目录失败")
        touch()
        return ok()
    }

    private suspend fun move(params: JsonObject): OpReply {
        val source = params.path()
        if (!backend.exists(source)) return fail("E_NOTFOUND", "源路径不存在")
        val destination = params.string("to").orEmpty()
        backend.checkPath(destination)
        if (!backend.isDirectory(parentOf(destination))) return fail("E_NOTFOUND", "目标目录不存在")
        if (backend.isFile(destination)) archiveBefore(destination)
        busyGuarded(renameOrDelete = true) { backend.move(source, destination) }
        touch()
        return ok()
    }

    private suspend fun delete(params: JsonObject): OpReply {
        val path = params.path()
        if (path.isEmpty()) return fail("E_TRAVERSAL", "不能删除共享根")
        if (!backend.exists(path)) return fail("E_NOTFOUND", "路径不存在")
        val file = backend.isFile(path)
        val size = if (file) backend.size(path) ?: 0L else 0L
        val at = System.currentTimeMillis() / 1000
        if (file) archiveBefore(path, at)
        if (!busyGuarded(renameOrDelete = true) { backend.delete(path) }) return fail("E_IO", "删除失败（目录可能非空）")
        if (file) tombstones?.record(path, at, size)
        touch()
        return ok()
    }

    private fun hash(params: JsonObject): OpReply {
        val (sha256, size) = backend.hash(params.path()) ?: return fail("E_NOTFOUND", "文件不存在")
        return ok {
            put("sha256", sha256)
            put("size", size)
        }
    }

    private suspend fun manifest(params: JsonObject): OpReply {
        val directory = params.path()
        if (!backend.isDirectory(directory)) return fail("E_NOTFOUND", "目录不存在")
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

    private suspend fun manifestSig(params: JsonObject): OpReply {
        val directory = params.path()
        if (!backend.isDirectory(directory)) return fail("E_NOTFOUND", "目录不存在")
        val rows = manifestRows(directory)
        val identity = backend as? RootIdentity
        return ok {
            put("sig", manifestDigest(rows))
            put("count", rows.size)
            if (identity != null) {
                put("root", identity.rootId)
                identity.rootMode?.let { put("root_mode", it.wire) }
            }
        }
    }

    private suspend fun manifestPage(params: JsonObject): OpReply {
        val directory = params.path()
        if (!backend.isDirectory(directory)) return fail("E_NOTFOUND", "目录不存在")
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
        val path = params.path()
        return ok {
            put("offset", backend.size(path + PART_SUFFIX) ?: 0L)
        }
    }

    private suspend fun tombstones(params: JsonObject): OpReply {
        params.requireShare()
        val since = params["since"]?.let { (it as? JsonPrimitive)?.content?.toDoubleOrNull() } ?: 0.0
        val rawLimit = params.long("limit")
        val limit = if (rawLimit == 0L) TombstoneStore.DEFAULT_LIMIT.toLong() else rawLimit
        if (limit !in 1..TombstoneStore.PAGE_MAX.toLong()) return fail("E_LIMIT", "删除记忆条数超限")
        val cursor = params.long("cursor").coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        val page = tombstones?.page(since, cursor, limit.toInt()) ?: TombstonePage(emptyList(), 0, 0)
        return ok {
            put(
                "entries",
                buildJsonArray {
                    page.entries.forEach { row ->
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
            put("next", page.next.toLong())
            put("total", page.total.toLong())
        }
    }

    private suspend fun manifestRows(directory: String): List<ManifestRow> {
        val now = clock()
        val cached = manifestCache
        if (cached != null &&
            cached.directory == directory &&
            cached.epoch == epoch &&
            now - cached.at <= MANIFEST_TTL_MS
        ) {
            return cached.rows
        }

        val rows = backend.walk(directory).sortedBy { it.path }
        manifestCache = ManifestCache(directory, epoch, now, rows)
        tombstones?.observeManifest(
            directory,
            rows.filterNot { it.dir }.associate { it.path to it.size },
        )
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

    /** 归档失败不能阻断主操作；取消仍要向上传播。 */
    private suspend fun archiveBefore(path: String, at: Long? = null) {
        val store = archive ?: return
        try {
            store.archive(backend, path, at)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 第二道保险：archive() 自身已吞掉失败；取消仍要向上传播。
            currentCoroutineContext().ensureActive()
        }
    }

    private inline fun <T> busyGuarded(renameOrDelete: Boolean, block: () -> T): T =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isBusyError(e, renameOrDelete)) throw BusyFailure() else throw e
        }

    private class BusyFailure : RuntimeException()

    private fun touch() {
        epoch++
        manifestCache = null
    }

    private fun JsonObject.requireShare() {
        if (string("share") != shareId) throw PathRejected("E_TRAVERSAL", "没有这个共享")
    }

    /** 路径合法性在进入任何读写前检查；空串代表共享根。 */
    private fun JsonObject.path(): String {
        requireShare()
        val relative = string("path").orEmpty()
        backend.checkPath(relative)
        return relative
    }

    private fun parentOf(relative: String): String =
        if (relative.contains('/')) relative.substringBeforeLast('/') else ""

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

    private data class ManifestCache(
        val directory: String,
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

        internal const val MANIFEST_TTL_MS = 5_000L
        private val EMPTY = ByteArray(0)
    }
}
