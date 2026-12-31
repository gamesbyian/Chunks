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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** Dark stays the default, so an update never changes an existing appearance. */
internal enum class AppTheme(private val labelMessage: Message) {
    SYSTEM(message("app_theme_preference.follow_system", "Follow system")), DARK(message("app_theme_preference.dark", "Dark")), LIGHT(message("app_theme_preference.light", "Light"));
    val label: String get() = labelMessage.text

    fun light(systemDark: Boolean): Boolean = this == LIGHT || (this == SYSTEM && !systemDark)
}

/** Owner of the app theme choice. The applied value is snapshot state; storage happens off the main thread. */
internal object AppThemePreference {
    private const val KEY = "theme"

    var current by mutableStateOf(AppTheme.DARK)
        private set

    /** Called once before the first frame. An unknown or unreadable value keeps the default. */
    fun load(context: Context) {
        val stored = try { AppearancePreferences.preferences(context).getString(KEY, null) }
            catch (_: RuntimeException) { null }
        current = AppTheme.entries.firstOrNull { it.name == stored } ?: AppTheme.DARK
    }

    /** Applied only after it was saved, so a restart cannot quietly change the look. */
    suspend fun choose(context: Context, theme: AppTheme, reviewed: AppTheme = current): Boolean =
        AppearancePreferences.commit(context, { current == reviewed }, { putString(KEY, theme.name) }) {
            current = theme
        }
}

@Composable
internal fun AppThemeOptions(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val reviewed = AppThemePreference.current
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(SettingsRegistry.appTheme.label, Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleSmall)
        FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppTheme.entries.forEach { theme ->
                FilterChip(selected = reviewed == theme, enabled = !saving, onClick = {
                    if (!saving && theme != reviewed) {
                        saving = true
                        scope.launch {
                            try { failed = !AppThemePreference.choose(context, theme, reviewed) } finally { saving = false }
                        }
                    }
                }, label = { Text(theme.label) }, modifier = Modifier.heightIn(min = 48.dp))
            }
        }
        if (failed) Text(tr("app_theme_preference.could_not_save_this_theme", "Could not save this theme."), color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall)
    }
}
