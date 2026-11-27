package com.mozunitor.app.feature.panels

import com.mozunitor.app.core.model.SessionState
import org.junit.Assert.assertEquals
import org.junit.Test

class PanelActionsTest {

    @Test
    fun `已登录卡片可以打开总览并登出`() {
        val actions = panelActions(SessionState.LoggedIn(csrf = "token", scope = "admin"), hasPin = true)

        assertEquals(listOf(PanelAction.OPEN_OVERVIEW, PanelAction.LOGOUT), actions)
    }

    @Test
    fun `未登录且已固定指纹时只提供登录`() {
        assertEquals(listOf(PanelAction.LOGIN), panelActions(SessionState.LoggedOut, hasPin = true))
    }

    @Test
    fun `未固定指纹的未登录卡片没有可用动作`() {
        assertEquals(emptyList<PanelAction>(), panelActions(SessionState.LoggedOut, hasPin = false))
    }
}
