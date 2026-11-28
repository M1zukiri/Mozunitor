package com.mozunitor.app.feature.pair

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.mozunitor.app.AppContainer
import com.mozunitor.app.feature.sync.SyncScreen

private const val NONE = 0
private const val PAIR = 1
private const val SYNC = 2

@Composable
fun PairEntryHost(container: AppContainer, showEntry: Boolean = true) {
    var screen by rememberSaveable { mutableIntStateOf(NONE) }
    var returnToSync by rememberSaveable { mutableStateOf(false) }
    var refreshKey by rememberSaveable { mutableIntStateOf(0) }

    BackHandler(enabled = screen != NONE) { screen = NONE }

    Box(modifier = Modifier.fillMaxSize()) {
        when (screen) {
            PAIR -> PairScreen(
                container = container,
                onClose = {
                    if (returnToSync) {
                        screen = SYNC
                        refreshKey++
                    } else {
                        screen = NONE
                    }
                },
                onOpenSync = {
                    screen = SYNC
                    returnToSync = false
                    refreshKey++
                },
            )

            SYNC -> SyncScreen(
                container = container,
                onBack = { screen = NONE },
                onOpenPairing = {
                    screen = PAIR
                    returnToSync = true
                },
                refreshKey = refreshKey,
            )

            else -> {
                if (showEntry) {
                    ExtendedFloatingActionButton(
                        onClick = {
                            screen = PAIR
                            returnToSync = false
                        },
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 16.dp, bottom = 88.dp),
                    ) {
                        Text("设备桥")
                    }
                }
            }
        }
    }
}
