package com.mozunitor.app.core.device

import kotlinx.serialization.Serializable

/** 一台已配对设备。令牌只允许出现在这里与加密存储中，UI 只展示前 4 位。 */
@Serializable
data class DeviceCredentials(
    val panelId: String,
    val panelName: String,
    val baseUrl: String,
    val certSha256: String,
    val deviceId: String,
    val deviceName: String,
    val token: String,
    val createdAt: Long,
) {
    val tokenPreview: String get() = token.take(4) + "…"

    val endpoint: String get() = baseUrl.trimEnd('/') + "/api/device/channel"

    override fun toString(): String =
        "DeviceCredentials(panelId=$panelId, panelName=$panelName, baseUrl=$baseUrl, " +
            "certSha256=$certSha256, deviceId=$deviceId, deviceName=$deviceName, " +
            "token=$tokenPreview, createdAt=$createdAt)"
}
