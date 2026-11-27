package com.mozunitor.app.feature.sync

import com.mozunitor.app.R
import com.mozunitor.app.core.device.DeviceApiError
import com.mozunitor.app.core.device.SyncConflict
import com.mozunitor.app.core.device.SyncProgress
import com.mozunitor.app.core.device.SyncTask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncModelsTest {

    private fun task(
        id: String = "t1",
        enabled: Boolean = true,
        state: String = "idle",
        mode: String = "both",
        progress: SyncProgress? = null,
        waitingReason: String = "",
    ) = SyncTask(
        id = id,
        name = "任务 $id",
        enabled = enabled,
        state = state,
        mode = mode,
        localPath = "/sdcard/Mozunitor",
        remotePath = "",
        progress = progress,
        waitingReason = waitingReason,
    )

    @Test
    fun `显式状态优先于 enabled`() {
        assertEquals(SyncTaskState.TRANSFERRING, task(state = "transferring", enabled = false).displayState())
        assertEquals(SyncTaskState.PAUSED, task(state = "paused", enabled = true).displayState())
        assertEquals(SyncTaskState.ERROR, task(state = "error").displayState())
        assertEquals(SyncTaskState.WAITING, task(state = "waiting").displayState())
        assertEquals(SyncTaskState.RETRYING, task(state = "retrying").displayState())
        assertEquals(SyncTaskState.SCANNING, task(state = "scanning").displayState())
    }

    @Test
    fun `idle 与未知状态按 enabled 推导`() {
        assertEquals(SyncTaskState.IDLE, task(state = "idle", enabled = true).displayState())
        assertEquals(SyncTaskState.DISABLED, task(state = "idle", enabled = false).displayState())
        assertEquals(SyncTaskState.IDLE, task(state = "", enabled = true).displayState())
        assertEquals(SyncTaskState.DISABLED, task(state = "", enabled = false).displayState())
        assertEquals(SyncTaskState.UNKNOWN, task(state = "frobnicating").displayState())
        assertEquals(SyncTaskState.DISABLED, task(state = "frobnicating", enabled = false).displayState())
    }

    @Test
    fun `状态标签覆盖全部枚举`() {
        assertEquals(R.string.sync_state_idle, SyncTaskState.IDLE.labelRes())
        assertEquals(R.string.sync_state_scanning, SyncTaskState.SCANNING.labelRes())
        assertEquals(R.string.sync_state_transferring, SyncTaskState.TRANSFERRING.labelRes())
        assertEquals(R.string.sync_state_waiting, SyncTaskState.WAITING.labelRes())
        assertEquals(R.string.sync_state_retrying, SyncTaskState.RETRYING.labelRes())
        assertEquals(R.string.sync_state_paused, SyncTaskState.PAUSED.labelRes())
        assertEquals(R.string.sync_state_error, SyncTaskState.ERROR.labelRes())
        assertEquals(R.string.sync_state_disabled, SyncTaskState.DISABLED.labelRes())
        assertEquals(R.string.sync_state_unknown, SyncTaskState.UNKNOWN.labelRes())
    }

    @Test
    fun `暂停任务只显示继续按钮`() {
        assertEquals(listOf(SyncAction.RUN, SyncAction.PAUSE), actionsFor(task(enabled = true)))
        assertEquals(listOf(SyncAction.RESUME), actionsFor(task(enabled = false, state = "paused")))
        assertEquals(listOf(SyncAction.RESUME), actionsFor(task(enabled = false, state = "idle")))
    }

    @Test
    fun `动作映射到接口 op 与标签`() {
        assertEquals(R.string.sync_action_run, SyncAction.RUN.labelRes())
        assertEquals(R.string.sync_action_pause, SyncAction.PAUSE.labelRes())
        assertEquals(R.string.sync_action_resume, SyncAction.RESUME.labelRes())
        assertEquals("run", SyncAction.RUN.op().wire)
        assertEquals("pause", SyncAction.PAUSE.op().wire)
        assertEquals("resume", SyncAction.RESUME.op().wire)
    }

    @Test
    fun `方向标签与未知模式`() {
        assertEquals(R.string.sync_mode_both, modeLabelRes("both"))
        assertEquals(R.string.sync_mode_pull, modeLabelRes("PULL"))
        assertNull(modeLabelRes(""))
        assertNull(modeLabelRes("mirror"))
    }

    @Test
    fun `进度百分比截断在 0 到 100`() {
        assertEquals(0, progressPercent(null))
        assertEquals(0, progressPercent(SyncProgress(total = 0, done = 5)))
        assertEquals(33, progressPercent(SyncProgress(total = 3, done = 1)))
        assertEquals(100, progressPercent(SyncProgress(total = 3, done = 5)))
        assertEquals(0, progressPercent(SyncProgress(total = 3, done = -1)))
    }

    @Test
    fun `字节与速度格式化`() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("1023 B", formatBytes(1023))
        assertEquals("1.0 KB", formatBytes(1024))
        assertEquals("1.5 KB", formatBytes(1536))
        assertEquals("1.0 MB", formatBytes(1024L * 1024))
        assertEquals("1.0 GB", formatBytes(1024L * 1024 * 1024))
        assertEquals("2.0 KB/s", formatSpeed(2048))
    }

    @Test
    fun `冲突按时间倒序且坏时间排最后`() {
        val older = SyncConflict(taskId = "t", path = "a", local = "l1", remote = "r1", kept = "both", at = "2026-11-27T10:00:00Z")
        val newer = SyncConflict(taskId = "t", path = "b", local = "l2", remote = "r2", kept = "both", at = "2026-11-27T11:00:00Z")
        val broken = SyncConflict(taskId = "t", path = "c", local = "l3", remote = "r3", kept = "both", at = "not-a-time")

        val sorted = sortedConflicts(listOf(older, broken, newer))

        assertEquals(listOf("b", "a", "c"), sorted.map { it.path })
    }

    @Test
    fun `冲突时间格式化失败时原样返回`() {
        assertTrue(formatConflictTime("2026-11-27T10:00:00Z").matches(Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}")))
        assertEquals("not-a-time", formatConflictTime("not-a-time"))
    }

    @Test
    fun `错误映射到中文文案`() {
        assertEquals(SyncMessage.Res(R.string.sync_token_invalid), messageFor(DeviceApiError.Unauthorized))
        assertEquals(SyncMessage.Res(R.string.sync_forbidden), messageFor(DeviceApiError.Forbidden))
        assertEquals(SyncMessage.Res(R.string.sync_pin_mismatch), messageFor(DeviceApiError.PinMismatch))
        assertEquals(SyncMessage.Res(R.string.sync_task_missing), messageFor(DeviceApiError.NotFound))
        assertEquals(SyncMessage.Res(R.string.sync_task_running), messageFor(DeviceApiError.Conflict))
        assertEquals(SyncMessage.Res(R.string.sync_channel_down), messageFor(DeviceApiError.Network("超时")))
        assertEquals(SyncMessage.Res(R.string.sync_bad_response), messageFor(DeviceApiError.Malformed))
        assertEquals(
            SyncMessage.ResArg(R.string.sync_bad_request, listOf("任务已暂停，请先继续同步")),
            messageFor(DeviceApiError.BadRequest("任务已暂停，请先继续同步")),
        )
        assertEquals(
            SyncMessage.ResArg(R.string.sync_rate_limited, listOf("2")),
            messageFor(DeviceApiError.RateLimited(2)),
        )
        assertEquals(
            SyncMessage.ResArg(R.string.sync_server_error, listOf("500", "遍历失败")),
            messageFor(DeviceApiError.Server(500, "遍历失败")),
        )
    }
}
