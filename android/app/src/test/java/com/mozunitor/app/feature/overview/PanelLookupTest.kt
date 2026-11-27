package com.mozunitor.app.feature.overview

import com.mozunitor.app.core.model.PanelConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class PanelLookupTest {

    private val panel = PanelConfig(
        id = "d3",
        name = "D3",
        baseUrl = "https://127.0.0.1:18543",
        username = "<admin>",
        certSha256 = "ab".repeat(32),
    )

    @Test
    fun `配置未读出时保持加载态`() {
        assertEquals(PanelLookup.Loading, lookupPanel(null, "d3"))
    }

    @Test
    fun `配置中没有该面板时显示不存在`() {
        assertEquals(PanelLookup.Missing, lookupPanel(emptyList(), "d3"))
        assertEquals(PanelLookup.Missing, lookupPanel(listOf(panel), "other"))
    }

    @Test
    fun `命中时返回面板`() {
        assertEquals(PanelLookup.Found(panel), lookupPanel(listOf(panel), "d3"))
    }
}
