package com.mozunitor.app.feature.ops

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * 服务端 sections 的只读模型。kind 只认 kv/table/notes/text；
 * 表格列由服务端下发，客户端不假定固定列。
 */
sealed interface OpsSection {
    val title: String

    data class Kv(
        override val title: String,
        val rows: List<OpsKvRow>,
    ) : OpsSection

    data class Table(
        override val title: String,
        val cols: List<String>,
        val rows: List<List<String>>,
    ) : OpsSection

    data class Notes(
        override val title: String,
        val items: List<OpsNote>,
    ) : OpsSection

    data class Text(
        override val title: String,
        val text: String,
        val mono: Boolean,
    ) : OpsSection
}

data class OpsKvRow(val label: String, val value: String)

data class OpsNote(val level: String, val text: String)

data class OpsStep(val label: String, val message: String)

data class OpsResult(
    val title: String,
    val ok: Boolean,
    val steps: List<OpsStep> = emptyList(),
    val sections: List<OpsSection> = emptyList(),
    val elapsedSeconds: Double? = null,
    val freedMb: Double? = null,
    val needsElevation: Boolean = false,
)

object OpsSections {
    /** 解析失败返回 null；缺少 sections 视为空。 */
    fun parse(body: String, json: Json): List<OpsSection>? {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: return null
        return parse(root)
    }

    fun parse(root: JsonObject): List<OpsSection> {
        val sections = root["sections"] as? JsonArray ?: return emptyList()
        return sections.mapNotNull { parseSection(it) }
    }

    private fun parseSection(element: JsonElement): OpsSection? {
        val obj = element as? JsonObject ?: return null
        val title = obj.string("title").orEmpty()
        return when (obj.string("kind")?.trim()?.lowercase()) {
            "kv" -> OpsSection.Kv(
                title = title,
                rows = (obj["rows"] as? JsonArray).orEmpty().mapNotNull { row ->
                    val item = row as? JsonObject ?: return@mapNotNull null
                    OpsKvRow(
                        label = item.string("label").orEmpty(),
                        value = cellText(item["value"]),
                    )
                },
            )

            "table" -> OpsSection.Table(
                title = title,
                cols = (obj["cols"] as? JsonArray).orEmpty()
                    .map { cellText(it) },
                rows = (obj["rows"] as? JsonArray).orEmpty().map { row ->
                    when (row) {
                        is JsonObject -> (row["cells"] as? JsonArray).orEmpty().map { cellText(it) }
                        is JsonArray -> row.map { cellText(it) }
                        else -> emptyList()
                    }
                },
            )

            "notes" -> OpsSection.Notes(
                title = title,
                items = (obj["items"] as? JsonArray).orEmpty().mapNotNull { item ->
                    val note = item as? JsonObject ?: return@mapNotNull null
                    OpsNote(
                        level = note.string("level").orEmpty(),
                        text = note.string("text").orEmpty(),
                    )
                },
            )

            "text" -> OpsSection.Text(
                title = title,
                text = obj.string("text").orEmpty(),
                mono = obj.boolean("mono") ?: false,
            )

            else -> null
        }
    }

    private fun cellText(element: JsonElement?): String = when {
        element == null || element is JsonNull -> ""
        element is JsonPrimitive -> element.content
        element is JsonObject ->
            element.string("t") ?: element.string("text") ?: element.string("btn").orEmpty()
        element is JsonArray -> element.joinToString(" ") { cellText(it) }
        else -> ""
    }
}

object OpsResultParser {
    fun parse(body: String, json: Json, title: String): OpsResult? {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: return null
        val steps = (root["steps"] as? JsonArray).orEmpty().mapNotNull { element ->
            when (element) {
                is JsonObject -> OpsStep(
                    label = element.string("t").orEmpty(),
                    message = element.string("msg").orEmpty()
                        .ifBlank { element.string("text").orEmpty() },
                )

                is JsonPrimitive -> OpsStep("", element.content)
                else -> null
            }
        }
        return OpsResult(
            title = title,
            ok = root.boolean("ok") ?: root.boolean("started") ?: true,
            steps = steps,
            sections = OpsSections.parse(root),
            elapsedSeconds = root.double("elapsed_s"),
            freedMb = root.double("freed_mb"),
            needsElevation = root.boolean("needs_elevation") ?: false,
        )
    }
}
