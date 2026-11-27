package com.mozunitor.app.core.auth

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class LoginRequest(val username: String, val password: String)

@Serializable
data class LoginResponse(
    val ok: Boolean = false,
    val scope: String = "",
    val csrf: String = "",
    val node: NodeInfo = NodeInfo(),
    val account: AccountInfo = AccountInfo(),
    val version: String = "",
)

@Serializable
data class NodeInfo(val id: String = "", val name: String = "")

/** 服务端 `account` 是公开视图对象，不是用户名。 */
@Serializable
data class AccountInfo(
    val exists: Boolean = false,
    val created: Double = 0.0,
    val rotated: Double = 0.0,
    @SerialName("username_len") val usernameLen: Int = 0,
)

/** `/api/security` 的指纹在 `network` 子对象里，顶层不出现。 */
@Serializable
data class SecuritySnapshot(val network: SecurityNetwork = SecurityNetwork())

@Serializable
data class SecurityNetwork(
    @SerialName("tls_fingerprint") val tlsFingerprint: String = "",
)

/** 读取服务端上报的指纹；字段缺失或格式不符时返回 null，由调用方按错误处理。 */
fun reportedTlsFingerprint(json: Json, body: String): String? = runCatching {
    json.decodeFromString(SecuritySnapshot.serializer(), body).network.tlsFingerprint
}.getOrNull()?.takeIf { it.isNotBlank() }

data class SessionInfo(
    val csrf: String,
    val scope: String,
    val nodeName: String?,
    val version: String?,
)
