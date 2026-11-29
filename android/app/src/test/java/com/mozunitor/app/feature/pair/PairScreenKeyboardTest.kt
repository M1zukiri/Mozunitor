package com.mozunitor.app.feature.pair

import androidx.compose.ui.text.input.ImeAction
import org.junit.Assert.assertEquals
import org.junit.Test

class PairScreenKeyboardTest {

    @Test
    fun `配对码键盘的完成键直接触发配对`() {
        assertEquals(ImeAction.Done, pairCodeKeyboardOptions().imeAction)
    }
}
