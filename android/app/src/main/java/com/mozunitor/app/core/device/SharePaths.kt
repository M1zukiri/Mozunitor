package com.mozunitor.app.core.device

import java.io.File

/** 路径被拒绝时携带 mozf1 错误码，交给 op 执行器包成失败结果。 */
class PathRejected(val code: String, override val message: String) : Exception(message)

/**
 * 把共享根内的相对路径解析成真实文件。
 *
 * 比桌面端更严：除 NUL、反斜杠、`.`/`..` 外，绝对路径与盘符也直接拒绝，
 * 解析结果（含符号链接）必须仍在根内。
 */
object SharePaths {

    private val DRIVE_PREFIX = Regex("^[A-Za-z]:")

    fun resolve(root: File, relative: String): File {
        if (relative.contains('\u0000') || relative.contains('\\')) reject("路径不合法")
        if (relative.startsWith("/") || DRIVE_PREFIX.containsMatchIn(relative)) reject("路径不合法")

        val parts = relative.split('/').filter { it.isNotEmpty() }
        for (part in parts) {
            if (part == "." || part == "..") reject("路径不合法")
        }

        val canonicalRoot = root.canonicalFile
        val target = if (parts.isEmpty()) canonicalRoot else File(canonicalRoot, parts.joinToString("/"))
        val canonical = target.canonicalFile
        if (canonical != canonicalRoot && !canonical.path.startsWith(canonicalRoot.path + File.separator)) {
            reject("路径越界")
        }
        return canonical
    }

    private fun reject(message: String): Nothing =
        throw PathRejected(CODE, message)

    const val CODE = "E_TRAVERSAL"
}
