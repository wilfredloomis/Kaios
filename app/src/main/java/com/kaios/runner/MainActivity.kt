package com.kaios.runner

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.kaios.runner.ui.launcher.LauncherScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val darkTheme = isSystemInDarkTheme()
            MaterialTheme(
                colorScheme = if (darkTheme) {
                    darkColorScheme(
                        primary = Color(0xFFFF8A57),
                        onPrimary = Color(0xFF351000),
                        background = Color(0xFF111217),
                        onBackground = Color(0xFFF1F1F4),
                        surface = Color(0xFF1C1D24),
                        onSurface = Color(0xFFF1F1F4),
                        surfaceVariant = Color(0xFF292A33),
                        onSurfaceVariant = Color(0xFFC4C5CC)
                    )
                } else {
                    lightColorScheme(
                        primary = Color(0xFFE85D24),
                        onPrimary = Color.White,
                        background = Color(0xFFF7F7FA),
                        onBackground = Color(0xFF202124),
                        surface = Color.White,
                        onSurface = Color(0xFF202124),
                        surfaceVariant = Color(0xFFEDEDF3),
                        onSurfaceVariant = Color(0xFF5F6368)
                    )
                }
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    LauncherScreen()
                }
            }
        }
    }
}
