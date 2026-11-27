package com.mozunitor.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import com.mozunitor.app.core.device.DeviceBridge
import com.mozunitor.app.core.ui.theme.MozunitorTheme
import com.mozunitor.app.feature.navigation.MozunitorNavHost
import com.mozunitor.app.feature.pair.PairEntryHost

class MainActivity : ComponentActivity() {

    private lateinit var bridge: DeviceBridge

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as MozunitorApplication).container
        bridge = DeviceBridge(this)
        setContent {
            MozunitorTheme {
                Box(Modifier.fillMaxSize()) {
                    MozunitorNavHost(container)
                    PairEntryHost(container, bridge)
                }
            }
        }
    }

    override fun onDestroy() {
        bridge.stop()
        super.onDestroy()
    }
}
