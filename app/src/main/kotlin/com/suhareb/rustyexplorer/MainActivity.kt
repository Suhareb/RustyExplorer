package com.suhareb.rustyexplorer

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.suhareb.rustyexplorer.feature.browser.ExplorerScreen
import com.suhareb.rustyexplorer.ui.theme.RustyTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            RustyTheme {
                ExplorerScreen()
            }
        }
    }
}
