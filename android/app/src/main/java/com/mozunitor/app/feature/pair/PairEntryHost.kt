package com.mozunitor.app.feature.pair

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.mozunitor.app.AppContainer

@Composable
fun PairEntryHost(container: AppContainer) {
    var open by rememberSaveable { mutableStateOf(false) }

    BackHandler(enabled = open) { open = false }

    Box(modifier = Modifier.fillMaxSize()) {
        if (open) {
            PairScreen(container, onClose = { open = false })
        } else {
            ExtendedFloatingActionButton(
                onClick = { open = true },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = 88.dp),
            ) {
                Text("设备桥")
            }
        }
    }
}
