package com.mozunitor.app.core.device

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceCredentialsTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun token(): String =
        listOf("mozd", "0123456789abcdef".repeat(3)).joinToString("_")

    private fun credentials(): DeviceCredentials = DeviceCredentials(
        panelId = "p1",
        panelName = "测试面板",
        baseUrl = "https://panel.example:8443/",
        certSha256 = "ab".repeat(32),
        deviceId = "dev_0123456789ab",
        deviceName = "Android 设备",
        token = token(),
        createdAt = 1_700_000_000_000L,
    )

    @Test
    fun `序列化往返保留全部字段`() {
        val original = credentials()
        val text = json.encodeToString(DeviceCredentials.serializer(), original)
        val decoded = json.decodeFromString(DeviceCredentials.serializer(), text)
        assertEquals(original, decoded)
    }

    @Test
    fun `令牌预览只保留前四位`() {
        assertEquals("mozd…", credentials().tokenPreview)
    }

    @Test
    fun `endpoint 去掉结尾斜杠后拼接通道路径`() {
        assertEquals(
            "https://panel.example:8443/api/device/channel",
            credentials().endpoint,
        )
    }

    @Test
    fun `toString 不泄漏完整令牌`() {
        val text = credentials().toString()
        assertFalse(text.contains(token()))
        assertTrue(text.contains("token=mozd…"))
    }
}
