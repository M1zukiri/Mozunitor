package com.mozunitor.app.feature.ops

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.round

/** `/api/state` 在本页只需要服务、停止/重启声明与 ops。 */
@Serializable
internal data class OpsState(
    val groups: List<OpsGroup> = emptyList(),
)

@Serializable
internal data class OpsGroup(
    val id: String = "",
    val title: String = "",
    val items: List<OpsItem> = emptyList(),
)

@Serializable
internal data class OpsItem(
    val id: String = "",
    val name: String = "",
    val status: String = "",
    @SerialName("restart_kind") val restartKind: String = "",
    @SerialName("restart_why") val restartWhy: String? = null,
    val stoppable: Boolean = false,
    @SerialName("stop_warn") val stopWarn: String? = null,
    val ops: List<JsonObject> = emptyList(),
)

enum class OpsKind {
    LINK,
    VIEW,
    PANEL,
    ACTION,
    SCRIPT,
    RUN,
    ;

    companion object {
        fun from(value: String?): OpsKind? = when (value?.trim()?.lowercase()) {
            "link" -> LINK
            "view" -> VIEW
            "panel" -> PANEL
            "action" -> ACTION
            "script" -> SCRIPT
            "run" -> RUN
            else -> null
        }
    }
}

enum class OpsLevel(val rank: Int) {
    READ(1),
    WRITE(2),
    ADMIN(3),
    ;

    companion object {
        fun from(value: String?): OpsLevel? = when (value?.trim()?.lowercase()) {
            "read" -> READ
            "write" -> WRITE
            "admin" -> ADMIN
            else -> null
        }
    }
}

enum class OpsFieldType {
    STRING,
    TEXT,
    INT,
    FLOAT,
    BOOL,
    CHOICE,
    ;

    companion object {
        fun from(value: String?): OpsFieldType = when (value?.trim()?.lowercase()) {
            "int", "integer" -> INT
            "float", "number", "decimal" -> FLOAT
            "bool", "boolean" -> BOOL
            "text", "textarea" -> TEXT
            "choice", "select" -> CHOICE
            else -> STRING
        }
    }
}

data class OpsField(
    val name: String,
    val label: String,
    val type: OpsFieldType,
    val choices: List<String> = emptyList(),
    val default: String = "",
    val note: String = "",
    val min: Double? = null,
    val max: Double? = null,
    val step: Double? = null,
)

data class OpsDefinition(
    val id: String,
    val name: String,
    val kind: OpsKind,
    val level: OpsLevel,
    val url: String? = null,
    val endpoint: String? = null,
    val body: JsonObject? = null,
    val fields: List<OpsField> = emptyList(),
) {
    val writes: Boolean get() = kind == OpsKind.ACTION || kind == OpsKind.SCRIPT || kind == OpsKind.RUN
}

data class OpsService(
    val id: String,
    val name: String,
    val status: String,
    val restartKind: String,
    val restartWhy: String,
    val stoppable: Boolean,
    val stopWarn: String?,
    val ops: List<OpsDefinition>,
)

data class OpsButtons(
    val canStop: Boolean,
    val canRestart: Boolean,
    val stopReason: String? = null,
    val restartReason: String? = null,
    val readOnly: Boolean = false,
)

object OpsPolicy {
    fun rank(scope: String?): Int = when (scope?.trim()?.lowercase()) {
        "admin" -> OpsLevel.ADMIN.rank
        "write" -> OpsLevel.WRITE.rank
        "read" -> OpsLevel.READ.rank
        else -> 0
    }

    fun canRun(scope: String?, level: OpsLevel): Boolean = rank(scope) >= level.rank

    fun visible(service: OpsService, scope: String?): List<OpsDefinition> =
        service.ops.filter { canRun(scope, it.level) && it.kind != OpsKind.LINK }

    /**
     * 停止/重启的可用性。`stoppable` 与 `restart_kind` 缺省时服务端没有对应声明，
     * 先禁用，避免把一个确定会失败的请求发出去。
     */
    fun buttons(service: OpsService, scope: String?): OpsButtons {
        if (!canRun(scope, OpsLevel.WRITE)) {
            return OpsButtons(
                canStop = false,
                canRestart = false,
                stopReason = "当前会话是只读权限",
                restartReason = "当前会话是只读权限",
                readOnly = true,
            )
        }
        val stopReason = when {
            !service.stoppable -> "该服务未声明停止方式"
            else -> null
        }
        val restartReason = when {
            service.restartKind.isBlank() || service.restartKind.equals("none", ignoreCase = true) ->
                service.restartWhy.ifBlank { "该服务未声明重启方式" }
            else -> null
        }
        return OpsButtons(
            canStop = stopReason == null,
            canRestart = restartReason == null,
            stopReason = stopReason,
            restartReason = restartReason,
        )
    }
}

/** 服务端按 name 收集提交字段；未声明 name 的字段忽略。 */
internal object OpsMapper {
    fun service(state: OpsState, serviceId: String): OpsService? =
        state.groups.asSequence()
            .flatMap { it.items.asSequence() }
            .firstOrNull { it.id == serviceId }
            ?.toService()

    private fun OpsItem.toService(): OpsService = OpsService(
        id = id,
        name = name.ifBlank { id },
        status = status,
        restartKind = restartKind,
        restartWhy = restartWhy.orEmpty(),
        stoppable = stoppable,
        stopWarn = stopWarn,
        ops = ops.mapNotNull { it.toDefinition() },
    )

    private fun JsonObject.toDefinition(): OpsDefinition? {
        val id = string("id")?.trim().orEmpty()
        val kind = OpsKind.from(string("kind")) ?: return null
        if (id.isBlank()) return null
        return OpsDefinition(
            id = id,
            name = string("name")?.trim().orEmpty().ifBlank { string("title")?.trim().orEmpty() }
                .ifBlank { id },
            kind = kind,
            level = level(this),
            url = string("url"),
            endpoint = string("endpoint"),
            body = this["body"] as? JsonObject,
            fields = (this["fields"] as? JsonArray)
                ?.mapNotNull { (it as? JsonObject)?.toField() }
                .orEmpty(),
        )
    }

    private fun level(op: JsonObject): OpsLevel {
        val raw = op.string("level")?.trim().orEmpty()
        if (raw.isNotEmpty()) return OpsLevel.from(raw) ?: OpsLevel.ADMIN
        return when (OpsKind.from(op.string("kind"))) {
            OpsKind.ACTION, OpsKind.RUN -> OpsLevel.WRITE
            else -> OpsLevel.READ
        }
    }

    private fun JsonObject.toField(): OpsField? {
        val name = string("name")?.trim().orEmpty()
        if (name.isBlank()) return null
        val from = this["from"]
        if (from != null && from != JsonNull) return null
        val choices = ((this["choices"] as? JsonArray) ?: (this["options"] as? JsonArray))
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            .orEmpty()
        return OpsField(
            name = name,
            label = string("label")?.trim().orEmpty()
                .ifBlank { string("title")?.trim().orEmpty() }
                .ifBlank { name },
            type = OpsFieldType.from(string("type")),
            choices = choices.distinct(),
            default = string("default").orEmpty(),
            note = string("note")?.trim().orEmpty()
                .ifBlank { string("help")?.trim().orEmpty() },
            min = double("min"),
            max = double("max"),
            step = double("step"),
        )
    }
}

object OpsFormDefaults {
    fun values(definition: OpsDefinition): Map<String, String> =
        definition.fields.associate { field -> field.name to initial(field) }

    private fun initial(field: OpsField): String = when (field.type) {
        OpsFieldType.BOOL -> (field.default.toBooleanStrictOrNull() ?: false).toString()
        OpsFieldType.CHOICE -> if (field.default in field.choices) field.default else ""
        else -> field.default
    }
}

enum class OpsFieldIssue {
    NUMBER,
    CHOICE,
    RANGE,
    STEP,
}

data class OpsFormError(val field: OpsField, val issue: OpsFieldIssue)

/**
 * 服务端契约没有 `required`：空字段直接不提交，由服务端决定是否接受。
 * 只有填了值才在客户端校验格式，避免可选字段被挡在本地。
 */
object OpsFormValidator {
    fun validate(definition: OpsDefinition, values: Map<String, String>): OpsFormError? {
        definition.fields.forEach { field ->
            val raw = values[field.name].orEmpty().trim()
            if (raw.isEmpty()) return@forEach
            when (field.type) {
                OpsFieldType.BOOL, OpsFieldType.STRING, OpsFieldType.TEXT -> Unit
                OpsFieldType.INT -> {
                    val number = raw.toLongOrNull() ?: return OpsFormError(field, OpsFieldIssue.NUMBER)
                    numberIssue(field, number.toDouble())?.let { return OpsFormError(field, it) }
                }
                OpsFieldType.FLOAT -> {
                    val number = raw.toDoubleOrNull()?.takeIf { it.isFinite() }
                        ?: return OpsFormError(field, OpsFieldIssue.NUMBER)
                    numberIssue(field, number)?.let { return OpsFormError(field, it) }
                }
                OpsFieldType.CHOICE ->
                    if (field.choices.isNotEmpty() && raw !in field.choices) {
                        return OpsFormError(field, OpsFieldIssue.CHOICE)
                    }
            }
        }
        return null
    }

    private fun numberIssue(field: OpsField, value: Double): OpsFieldIssue? {
        if (field.min != null && value < field.min) return OpsFieldIssue.RANGE
        if (field.max != null && value > field.max) return OpsFieldIssue.RANGE
        val step = field.step?.takeIf { it > 0 } ?: return null
        val steps = (value - (field.min ?: 0.0)) / step
        return if (abs(steps - round(steps)) > STEP_EPSILON) OpsFieldIssue.STEP else null
    }

    private const val STEP_EPSILON = 1e-9
}

object OpPayload {
    const val STOP_PATH = "/api/stop"
    const val RESTART_PATH = "/api/restart"

    fun stopBody(serviceId: String): String = buildJsonObject { put("id", serviceId) }.toString()

    fun opPath(serviceId: String, opId: String): String =
        "/api/op?id=${encode(serviceId)}&op=${encode(opId)}"

    fun historyPath(serviceId: String): String = "/api/history?id=${encode(serviceId)}"

    /**
     * 表单只提交服务端声明过的字段：空白文本不发，bool 总是发，int/float 转成数字。
     * run 类操作的 `op.body` 在服务端覆盖表单值，客户端先合并成同一结果。
     */
    fun formBody(definition: OpsDefinition, values: Map<String, String>): String {
        val form = buildJsonObject {
            definition.fields.forEach { field ->
                val raw = values[field.name].orEmpty()
                when (field.type) {
                    OpsFieldType.BOOL ->
                        put(field.name, raw.toBooleanStrictOrNull() ?: false)

                    OpsFieldType.INT -> raw.trim().toIntOrNull()?.let { put(field.name, it) }
                    OpsFieldType.FLOAT -> raw.trim().toDoubleOrNull()?.let { put(field.name, it) }
                    else -> if (raw.isNotBlank()) put(field.name, raw)
                }
            }
        }
        val body = if (definition.kind == OpsKind.RUN) merge(definition.body, form) else form
        return body.toString()
    }

    /** 与 `_handle_op` 的 `{**payload, **op.body}` 一致：固定字段覆盖表单字段。 */
    fun merge(fixed: JsonObject?, form: JsonObject): JsonObject = buildJsonObject {
        form.forEach { (key, value) -> put(key, value) }
        fixed?.forEach { (key, value) -> put(key, value) }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")
}

internal fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.boolean(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull

internal fun JsonObject.double(key: String): Double? =
    (this[key] as? JsonPrimitive)?.doubleOrNull

internal fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull
