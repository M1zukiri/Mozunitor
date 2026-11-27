package com.mozunitor.app.feature.links

import com.mozunitor.app.core.model.PanelUrl
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@Serializable
internal data class LinksState(
    val groups: List<LinksGroup> = emptyList(),
)

@Serializable
internal data class LinksGroup(
    val id: String = "",
    val title: String = "",
    val items: List<LinksItem> = emptyList(),
)

@Serializable
internal data class LinksItem(
    val id: String = "",
    val name: String = "",
    @SerialName("fwd_port") val fwdPort: Int? = null,
    val access: LinksAccess? = null,
    val ops: List<JsonObject> = emptyList(),
)

@Serializable
internal data class LinksAccess(
    val kind: String = "",
    val url: String = "",
    val label: String = "",
)

data class LinkEntry(val label: String, val url: String)

data class LinkService(val id: String, val name: String, val entries: List<LinkEntry>)

data class LinkSection(val id: String, val title: String, val services: List<LinkService>)

/** 把 /api/state 的服务项压成可打开的入口，只保留 http/https。 */
object LinkEntries {
    internal fun sections(state: LinksState, panel: PanelUrl): List<LinkSection> =
        state.groups.mapNotNull { group ->
            val services = group.items.mapNotNull { item ->
                val entries = entriesFor(item, panel)
                if (entries.isEmpty()) return@mapNotNull null
                LinkService(
                    id = item.id,
                    name = item.name.ifBlank { item.id },
                    entries = entries,
                )
            }
            if (services.isEmpty()) return@mapNotNull null
            LinkSection(
                id = group.id,
                title = group.title.ifBlank { group.id },
                services = services,
            )
        }

    private fun entriesFor(item: LinksItem, panel: PanelUrl): List<LinkEntry> {
        val fromOps = item.ops.mapNotNull { op ->
            val kind = op.string("kind") ?: return@mapNotNull null
            if (!kind.equals("link", ignoreCase = true)) return@mapNotNull null
            val label = op.string("label")?.trim().orEmpty()
                .ifBlank { op.string("name")?.trim().orEmpty() }
                .ifBlank { "打开" }
            entryOf(op.string("url").orEmpty(), label, item.fwdPort, panel)
        }
        if (fromOps.isNotEmpty()) return fromOps.distinctBy { it.url }

        val access = item.access ?: return emptyList()
        if (!access.kind.equals("url", ignoreCase = true)) return emptyList()
        val label = access.label.trim().ifBlank { "打开" }
        return listOfNotNull(entryOf(access.url, label, item.fwdPort, panel))
    }

    private fun entryOf(raw: String, label: String, fwdPort: Int?, panel: PanelUrl): LinkEntry? {
        if (!UrlSchemeGate.isAllowed(raw)) return null
        return LinkEntry(label, LinkUrl.rewrite(raw, panel, fwdPort))
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull
}
