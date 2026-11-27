package com.mozunitor.app.feature.sync

import androidx.annotation.StringRes
import com.mozunitor.app.R
import com.mozunitor.app.core.device.DeviceApiError
import com.mozunitor.app.core.device.SyncConflict
import com.mozunitor.app.core.device.SyncOp
import com.mozunitor.app.core.device.SyncProgress
import com.mozunitor.app.core.device.SyncTask
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class SyncTab { TASKS, CONFLICTS }

enum class SyncAction { RUN, PAUSE, RESUME }

enum class SyncTaskState {
    IDLE,
    SCANNING,
    TRANSFERRING,
    WAITING,
    RETRYING,
    PAUSED,
    ERROR,
    DISABLED,
    UNKNOWN,
}

sealed interface SyncMessage {
    data class Res(@StringRes val id: Int) : SyncMessage
    data class ResArg(@StringRes val id: Int, val args: List<String>) : SyncMessage
    data class Text(val value: String) : SyncMessage
}

fun SyncTask.displayState(): SyncTaskState = when (state.lowercase(Locale.ROOT)) {
    "scanning" -> SyncTaskState.SCANNING
    "transferring" -> SyncTaskState.TRANSFERRING
    "waiting" -> SyncTaskState.WAITING
    "retrying" -> SyncTaskState.RETRYING
    "paused" -> SyncTaskState.PAUSED
    "error" -> SyncTaskState.ERROR
    "idle", "" -> if (enabled) SyncTaskState.IDLE else SyncTaskState.DISABLED
    else -> if (enabled) SyncTaskState.UNKNOWN else SyncTaskState.DISABLED
}

@StringRes
fun SyncTaskState.labelRes(): Int = when (this) {
    SyncTaskState.IDLE -> R.string.sync_state_idle
    SyncTaskState.SCANNING -> R.string.sync_state_scanning
    SyncTaskState.TRANSFERRING -> R.string.sync_state_transferring
    SyncTaskState.WAITING -> R.string.sync_state_waiting
    SyncTaskState.RETRYING -> R.string.sync_state_retrying
    SyncTaskState.PAUSED -> R.string.sync_state_paused
    SyncTaskState.ERROR -> R.string.sync_state_error
    SyncTaskState.DISABLED -> R.string.sync_state_disabled
    SyncTaskState.UNKNOWN -> R.string.sync_state_unknown
}

fun actionsFor(task: SyncTask): List<SyncAction> =
    if (task.enabled) listOf(SyncAction.RUN, SyncAction.PAUSE) else listOf(SyncAction.RESUME)

@StringRes
fun SyncAction.labelRes(): Int = when (this) {
    SyncAction.RUN -> R.string.sync_action_run
    SyncAction.PAUSE -> R.string.sync_action_pause
    SyncAction.RESUME -> R.string.sync_action_resume
}

fun SyncAction.op(): SyncOp = when (this) {
    SyncAction.RUN -> SyncOp.RUN
    SyncAction.PAUSE -> SyncOp.PAUSE
    SyncAction.RESUME -> SyncOp.RESUME
}

@StringRes
fun modeLabelRes(mode: String): Int? = when (mode.lowercase(Locale.ROOT)) {
    "both" -> R.string.sync_mode_both
    "pull" -> R.string.sync_mode_pull
    else -> null
}

fun progressPercent(progress: SyncProgress?): Int {
    if (progress == null || progress.total <= 0) return 0
    return (progress.done.toLong() * 100L / progress.total).toInt().coerceIn(0, 100)
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble() / 1024.0
    var index = 0
    while (value >= 1024.0 && index < units.size - 1) {
        value /= 1024.0
        index++
    }
    return String.format(Locale.ROOT, "%.1f %s", value, units[index])
}

fun formatSpeed(bytesPerSecond: Long): String = "${formatBytes(bytesPerSecond)}/s"

private fun conflictInstant(at: String): Instant? =
    runCatching { OffsetDateTime.parse(at).toInstant() }.getOrNull()

fun sortedConflicts(rows: List<SyncConflict>): List<SyncConflict> =
    rows.sortedWith(
        compareByDescending<SyncConflict> { conflictInstant(it.at) ?: Instant.MIN },
    )

private val conflictTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

fun formatConflictTime(at: String): String {
    val instant = conflictInstant(at) ?: return at
    return instant.atZone(ZoneId.systemDefault()).format(conflictTimeFormatter)
}

fun messageFor(error: DeviceApiError): SyncMessage = when (error) {
    DeviceApiError.Unauthorized -> SyncMessage.Res(R.string.sync_token_invalid)
    DeviceApiError.Forbidden -> SyncMessage.Res(R.string.sync_forbidden)
    DeviceApiError.PinMismatch -> SyncMessage.Res(R.string.sync_pin_mismatch)
    is DeviceApiError.BadRequest -> SyncMessage.ResArg(
        R.string.sync_bad_request,
        listOf(error.detail),
    )
    DeviceApiError.NotFound -> SyncMessage.Res(R.string.sync_task_missing)
    DeviceApiError.Conflict -> SyncMessage.Res(R.string.sync_task_running)
    is DeviceApiError.RateLimited -> SyncMessage.ResArg(
        R.string.sync_rate_limited,
        listOf(error.retryAfterSeconds.toString()),
    )
    is DeviceApiError.Server -> SyncMessage.ResArg(
        R.string.sync_server_error,
        listOf(error.code.toString(), error.detail.ifBlank { "-" }),
    )
    is DeviceApiError.Network -> SyncMessage.Res(R.string.sync_channel_down)
    DeviceApiError.Malformed -> SyncMessage.Res(R.string.sync_bad_response)
}
