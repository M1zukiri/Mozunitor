package com.mozunitor.app.feature.login

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LoginInputTest {

    @Test
    fun `用户名为空时本地拒绝`() {
        assertEquals("请输入用户名", loginInputError(""))
        assertEquals("请输入用户名", loginInputError("   "))
    }

    @Test
    fun `用户名非空且口令为空时允许提交`() {
        assertNull(loginInputError("<admin>"))
    }
}
