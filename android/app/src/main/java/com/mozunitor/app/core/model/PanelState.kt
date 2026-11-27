package com.mozunitor.app.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * `GET /api/state` 中总览页使用的子集。
 *
 * 服务端还会返回 peers、mesh、restarts 等顶层字段；总览页不读取它们，
 * 解析时按 `ignoreUnknownKeys` 忽略。
 */
@Serializable
data class PanelState(
    val node: StateNode? = null,
    val summary: StateSummary? = null,
    val groups: List<ServiceGroup> = emptyList(),
    @SerialName("server_time") val serverTime: String = "",
    @SerialName("uptime_s") val uptimeSeconds: Long = 0,
)

@Serializable
data class StateNode(
    val id: String = "",
    val name: String = "",
)

@Serializable
data class StateSummary(
    val up: Int = 0,
    val down: Int = 0,
    val total: Int = 0,
    @SerialName("deps_broken") val depsBroken: Int = 0,
)

@Serializable
data class ServiceGroup(
    val id: String = "",
    val title: String = "",
    val items: List<ServiceItem> = emptyList(),
)

@Serializable
data class ServiceItem(
    val id: String = "",
    val name: String = "",
    val group: String = "",
    val tier: String = "",
    val status: String = "unknown",
    @SerialName("latency_ms") val latencyMs: Double? = null,
    val detail: String = "",
    val since: Double? = null,
    @SerialName("restart_kind") val restartKind: String = "",
    val stoppable: Boolean = false,
    val ops: List<JsonObject> = emptyList(),
    @SerialName("interface") val serviceInterface: ServiceInterface? = null,
    val needs: List<ServiceChip> = emptyList(),
    @SerialName("deps_broken") val depsBroken: List<String> = emptyList(),
) {
    val health: ServiceHealth get() = ServiceHealth.of(status)
}

/** 缺失或未知的 status 一律按 [ServiceHealth.UNKNOWN] 处理，不当作正常。 */
enum class ServiceHealth {
    UP,
    DOWN,
    UNKNOWN;

    companion object {
        fun of(raw: String): ServiceHealth = when (raw.trim().lowercase()) {
            "up" -> UP
            "down" -> DOWN
            else -> UNKNOWN
        }
    }
}

@Serializable
data class ServiceChip(
    val id: String = "",
    val label: String = "",
    val status: String = "",
)

@Serializable
data class ServiceInterface(
    val declared: Boolean = false,
    val valid: Boolean = true,
    val errors: List<String> = emptyList(),
)
