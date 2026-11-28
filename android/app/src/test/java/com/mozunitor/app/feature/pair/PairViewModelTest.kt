package com.mozunitor.app.feature.pair

import com.mozunitor.app.core.device.DeviceCredentials
import com.mozunitor.app.core.device.DeviceTokenStore
import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairViewModelTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun credentials(deviceId: String, name: String): DeviceCredentials = DeviceCredentials(
        panelId = "p1",
        panelName = "测试面板",
        baseUrl = "https://panel.example:8443",
        certSha256 = "0".repeat(64),
        deviceId = deviceId,
        deviceName = name,
        token = "mozd_0123456789abcdef",
        createdAt = 1L,
    )

    /** 令牌在同步页被 401 删掉后，配对页重读到的新列表与通道判定。 */
    @Test
    fun `令牌被移除后列表不再出现该设备，通道要停掉`() {
        val store = DeviceTokenStore(json = json)
        val kept = credentials("dev_kept", "保留设备")
        val removed = credentials("dev_removed", "失效设备")
        store.save(kept)
        store.save(removed)

        val before = store.list()
        assertTrue(before.any { it.deviceId == removed.deviceId })
        assertFalse(shouldStopChannel(removed, before))

        store.remove(removed.panelId, removed.deviceId)
        val after = store.list()

        assertFalse(after.any { it.deviceId == removed.deviceId })
        assertTrue(after.any { it.deviceId == kept.deviceId })
        assertTrue(shouldStopChannel(removed, after))
        assertFalse(shouldStopChannel(kept, after))
        assertFalse(shouldStopChannel(null, after))
    }
}
