package com.mozunitor.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.mozunitor.app.core.ui.theme.MozunitorTheme
import com.mozunitor.app.feature.navigation.MozunitorNavHost

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as MozunitorApplication).container
        setContent {
            MozunitorTheme {
                MozunitorNavHost(container)
            }
        }
    }
}
