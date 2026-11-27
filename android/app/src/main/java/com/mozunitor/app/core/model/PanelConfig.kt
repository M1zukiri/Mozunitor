package com.mozunitor.app.core.model

import kotlinx.serialization.Serializable

/** 面板配置。会话 Cookie 不在这里，只在内存里。 */
@Serializable
data class PanelConfig(
    val id: String,
    val name: String,
    val baseUrl: String,
    val username: String = "",
    val certSha256: String = "",
) {
    fun url(): Result<PanelUrl> = PanelUrl.parse(baseUrl)

    val hasPin: Boolean get() = certSha256.isNotBlank()
}
