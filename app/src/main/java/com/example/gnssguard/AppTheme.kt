package com.example.gnssguard

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Dark unless the user turned the light theme on in the settings. */
object ThemeSetting {
    private const val PREFS = "ui"
    private const val KEY = "lightTheme"
    private val _light = MutableStateFlow(false)
    val light: StateFlow<Boolean> = _light.asStateFlow()

    fun load(context: Context) {
        _light.value = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)
    }

    fun setLight(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
        _light.value = on
    }
}

/** The status and action colours are the same in both themes: white text on them is readable on either background. */
object AppColors {
    val Good = Color(0xFF2E7D32)
    val Warning = Color(0xFFF9A825)
    val OnWarning = Color(0xFF3E2700)
    val Bad = Color(0xFFC62828)
    /** The main action. Green, amber and red are left for statuses. */
    val Action = Color(0xFF1565C0)
}

private val Dark = darkColorScheme(
    primary = Color(0xFF90CAF9), onPrimary = Color(0xFF0B2A44),
    background = Color(0xFF111418), onBackground = Color(0xFFE3E5E9),
    surface = Color(0xFF111418), onSurface = Color(0xFFE3E5E9),
    surfaceVariant = Color(0xFF2A2F36), onSurfaceVariant = Color(0xFFC5CAD1),
    surfaceContainerHigh = Color(0xFF22272D), surfaceContainerHighest = Color(0xFF2A2F36),
    outline = Color(0xFF8B929B), outlineVariant = Color(0xFF434A53)
)

private val Light = lightColorScheme(
    primary = Color(0xFF1565C0), onPrimary = Color.White,
    background = Color(0xFFFAFBFD), onBackground = Color(0xFF1A1C1F),
    surface = Color(0xFFFAFBFD), onSurface = Color(0xFF1A1C1F),
    surfaceVariant = Color(0xFFE3E6EA), onSurfaceVariant = Color(0xFF43484F),
    surfaceContainerHigh = Color(0xFFEEF1F5), surfaceContainerHighest = Color(0xFFE3E6EA),
    outline = Color(0xFF737981), outlineVariant = Color(0xFFC4C9D0)
)

@Composable
fun AppTheme(light: Boolean, content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (light) Light else Dark, content = content)
