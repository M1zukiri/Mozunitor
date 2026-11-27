package com.mozunitor.app.core.auth

import kotlinx.serialization.Serializable

@Serializable
data class LoginRequest(val username: String, val password: String)

@Serializable
data class LoginResponse(
    val ok: Boolean = false,
    val scope: String = "",
    val csrf: String = "",
    val node: NodeInfo = NodeInfo(),
    val account: String = "",
    val version: String = "",
)

@Serializable
data class NodeInfo(val id: String = "", val name: String = "")

data class SessionInfo(
    val csrf: String,
    val scope: String,
    val nodeName: String?,
    val version: String?,
)
