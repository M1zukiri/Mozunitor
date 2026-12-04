package com.mozunitor.app.core.discovery

/**
 * 同一 id 只保留 ts 最大的一条；重复公告刷新存活时间。超过 30 s 未再收到即移除。
 */
internal class AnnounceTable(
    private val ttlMillis: Long = DISCOVERY_TTL_MS,
    private val maxEntries: Int = MAX_DISCOVERED,
) {

    private data class Entry(val panel: DiscoveredPanel, val receivedAt: Long)

    private val entries = LinkedHashMap<String, Entry>()
    private val lock = Any()

    fun accept(panel: DiscoveredPanel, receivedAt: Long) {
        synchronized(lock) {
            val existing = entries[panel.id]
            if (existing != null && panel.announcedAt <= existing.panel.announcedAt) {
                entries[panel.id] = existing.copy(receivedAt = receivedAt)
                return
            }
            if (existing == null && entries.size >= maxEntries) {
                val oldest = entries.minByOrNull { it.value.receivedAt }?.key ?: return
                entries.remove(oldest)
            }
            entries[panel.id] = Entry(panel, receivedAt)
        }
    }

    fun clear() = synchronized(lock) { entries.clear() }

    fun snapshot(now: Long): List<DiscoveredPanel> = synchronized(lock) {
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value.receivedAt > ttlMillis) iterator.remove()
        }
        entries.values.map { it.panel }.sortedWith(
            compareBy<DiscoveredPanel> { it.name.lowercase() }
                .thenBy { it.host }
                .thenBy { it.port },
        )
    }
}
