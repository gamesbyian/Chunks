package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Dark stays the default, so an update never changes an existing appearance. */
internal enum class AppTheme(val label: String) {
    SYSTEM("Follow system"), DARK("Dark"), LIGHT("Light");

    fun light(systemDark: Boolean): Boolean = this == LIGHT || (this == SYSTEM && !systemDark)
}

/** Owner of the app theme choice. The applied value is snapshot state; storage happens off the main thread. */
internal object AppThemePreference {
    private const val FILE = "app-appearance"
    private const val KEY = "theme"

    var current by mutableStateOf(AppTheme.DARK)
        private set

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Called once before the first frame. An unknown or unreadable value keeps the default. */
    fun load(context: Context) {
        val stored = try { prefs(context).getString(KEY, null) } catch (_: Exception) { null }
        current = AppTheme.entries.firstOrNull { it.name == stored } ?: AppTheme.DARK
    }

    /** Applied only after it was saved, so a restart cannot quietly change the look. */
    suspend fun choose(context: Context, theme: AppTheme): Boolean {
        val saved = withContext(Dispatchers.IO) { prefs(context).edit().putString(KEY, theme.name).commit() }
        if (saved) current = theme
        return saved
    }
}

@Composable
internal fun AppThemeOptions(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(SettingsRegistry.appTheme.label, Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleSmall)
        FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppTheme.entries.forEach { theme ->
                FilterChip(selected = AppThemePreference.current == theme, enabled = !saving, onClick = {
                    if (theme != AppThemePreference.current) {
                        saving = true
                        scope.launch {
                            try { failed = !AppThemePreference.choose(context, theme) } finally { saving = false }
                        }
                    }
                }, label = { Text(theme.label) }, modifier = Modifier.heightIn(min = 48.dp))
            }
        }
        if (failed) Text("Could not save this theme.", color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall)
    }
}

/** The app surface extends behind the system bars, so their icons must contrast with the applied theme. */
@Composable
internal fun ChunksSystemBars(window: android.view.Window) {
    val light = AppThemePreference.current.light(androidx.compose.foundation.isSystemInDarkTheme())
    androidx.compose.runtime.SideEffect {
        val bars = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        bars.isAppearanceLightStatusBars = light
        bars.isAppearanceLightNavigationBars = light
        val background = (if (light) ChunksLightPalette else ChunksDarkPalette).background
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(background.toArgb()))
    }
}
