package com.mozunitor.app.feature.pair

import com.mozunitor.app.core.device.ChannelPhase
import com.mozunitor.app.core.device.ChannelStatus
import com.mozunitor.app.core.device.DeviceCredentials
import com.mozunitor.app.core.device.DeviceTokenStore
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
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

    @Test
    fun `令牌被拒后失效设备出现在配对页且不能启动`() {
        val store = DeviceTokenStore(json = json)
        val kept = credentials("dev_kept", "保留设备")
        val removed = credentials("dev_removed", "失效设备")
        store.save(kept)
        store.save(removed)

        val before = store.list()
        store.remove(removed.panelId, removed.deviceId)
        val after = store.list()
        val invalid = invalidatedDevices(
            before,
            after,
            ChannelStatus(phase = ChannelPhase.FAILED, tokenRejected = true),
        )

        assertEquals(listOf(removed.deviceId), invalid.map { it.deviceId })
        val rows = deviceRows(after, invalid, active = null)
        val invalidRow = rows.single { it.credentials.deviceId == removed.deviceId }
        assertTrue(invalidRow.tokenInvalid)
        assertFalse(invalidRow.canStart)
        assertFalse(invalidRow.canStop)
        val keptRow = rows.single { it.credentials.deviceId == kept.deviceId }
        assertFalse(keptRow.tokenInvalid)
        assertTrue(keptRow.canStart)
    }

    @Test
    fun `网络与 429 失败不算令牌失效`() {
        val before = listOf(credentials("dev_a", "设备"))
        val after = emptyList<DeviceCredentials>()

        assertTrue(invalidatedDevices(before, after, ChannelStatus(phase = ChannelPhase.RETRYING)).isEmpty())
        assertTrue(invalidatedDevices(before, after, ChannelStatus(phase = ChannelPhase.FAILED)).isEmpty())
        assertTrue(invalidatedDevices(before, after, ChannelStatus(tokenRejected = true)).isEmpty())
        assertTrue(
            invalidatedDevices(
                before,
                after,
                ChannelStatus(phase = ChannelPhase.FAILED, tokenRejected = true),
            ).isNotEmpty(),
        )
    }

    @Test
    fun `重新配对后失效卡片不再单独显示`() {
        val old = credentials("dev_repair", "设备")
        val fresh = old.copy(token = "mozd_new", createdAt = 2L)

        val rows = deviceRows(listOf(fresh), listOf(old), active = fresh)

        assertEquals(1, rows.size)
        assertFalse(rows.single().tokenInvalid)
        assertTrue(rows.single().canStop)
        assertFalse(rows.single().canStart)
    }
}
