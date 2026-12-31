package io.github.gamesbyian.chunks

import android.app.NotificationManager
import android.content.Context
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.discovery.DiscoveryRuntime
import io.github.gamesbyian.chunks.discovery.DiscoveryWatchStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class AppNotificationStatus(
    val appEnabled: Boolean,
    /** Android's importance for each category; a category Android has not created yet is missing. */
    val importance: Map<String, Int>,
    val discovery: DiscoveryNoticeSettings
)

private data class DiscoveryNoticeSettings(val enabled: Boolean, val watch: DiscoveryWatchStore.Settings)

private fun discoveryNoticeSettings(context: Context, store: DiscoveryWatchStore = DiscoveryWatchStore(context)) =
    DiscoveryNoticeSettings(DiscoveryRuntime.gate(context).enabled, store.settings())

private fun notificationStatus(context: Context): AppNotificationStatus {
    val manager = context.getSystemService(NotificationManager::class.java)
    val channels = manager?.let(AppNoticeChannel::ensureLocalEvents).orEmpty()
    return AppNotificationStatus(manager?.areNotificationsEnabled() == true, channels, discoveryNoticeSettings(context))
}

@Composable
internal fun AppNotificationOptions(resumeTick: Int, onDiscover: (() -> Unit)?, visible: Boolean = true) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember(context) { mutableStateOf<AppNotificationStatus?>(null) }
    var saving by remember { mutableStateOf(false) }
    var editRevision by remember { mutableStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(context, resumeTick, visible) {
        if (!visible) return@LaunchedEffect
        val beforeRead = editRevision
        val observed = withContext(Dispatchers.IO) { notificationStatus(context) }
        val discovery = if (!saving && editRevision == beforeRead) observed.discovery else status?.discovery
        if (discovery != null) status = observed.copy(discovery = discovery)
    }
    val current = status ?: run { Text("Reading Android notification settings…"); return }

    fun openAndroid(channel: String? = null) {
        message = openNotificationSettings(context, channel)
    }

SettingsCard {
    Text(if (current.appEnabled) "Android allows notifications from Chunks." else "Notifications are disabled in Android settings.")
    OutlinedButton(onClick = { openAndroid() }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        GlyphLabel(R.drawable.chunks_glyph_settings, "Open Android notification settings")
    }
}
    NoticeCategories(current.appEnabled, current.importance, ::openAndroid)

SettingsCard {
    Text("Discovery", style = MaterialTheme.typography.titleSmall)
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = current.discovery.watch.notifyNewItems,
        enabled = !saving, role = Role.Switch, onValueChange = { enabled ->
            if (saving) return@toggleable
            saving = true
            editRevision++
            scope.launch {
                try {
                    val (confirmed, fresh) = withContext(Dispatchers.IO) {
                        val store = DiscoveryWatchStore(context)
                        store.setNotifications(enabled) to discoveryNoticeSettings(context, store)
                    }
                    status = status?.copy(discovery = fresh)
                    message = if (confirmed) null else "The feed alert preference could not be confirmed."
                } finally { saving = false }
            }
        }).testTag("chunks.options.discovery_notifications"), verticalAlignment = Alignment.CenterVertically) {
        Text("Notify about new feed items", modifier = Modifier.weight(1f))
        ChunksSwitch(identity = "feed-alerts", checked = current.discovery.watch.notifyNewItems, onCheckedChange = null)
    }
    Text(when {
        !current.discovery.enabled || !current.discovery.watch.enabled -> "Feed alerts wait until Discovery and background checks are enabled."
        !current.discovery.watch.notifyNewItems -> "New items will be available to review in Discover."
        else -> channelStatus(current.appEnabled, current.importance[AppNoticeChannel.DISCOVERY.id])
    }, style = MaterialTheme.typography.bodySmall)
    if (current.importance[AppNoticeChannel.DISCOVERY.id] != null) {
        OutlinedButton(onClick = { openAndroid(AppNoticeChannel.DISCOVERY.id) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Open Discovery notification channel")
        }
    }
    if (onDiscover != null) OutlinedButton(onClick = onDiscover, modifier = Modifier.heightIn(min = 48.dp)) {
        GlyphLabel(R.drawable.chunks_glyph_search, "Manage feed checks in Discover")
    }
}
    message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

/** Sound, silence and blocking belong to Android, one category at a time; this shows its current choice and opens it. */
@Composable
private fun NoticeCategories(appEnabled: Boolean, importance: Map<String, Int>, open: (String) -> Unit) {
    for (category in AppNoticeChannel.entries) {
        val about = category.optionsDescription ?: continue
        SettingsCard {
        Text(category.label, style = MaterialTheme.typography.titleSmall)
        Text(about + " " + channelStatus(appEnabled, importance[category.id]), style = MaterialTheme.typography.bodySmall)
        if (importance[category.id] != null) OutlinedButton(onClick = { open(category.id) },
            modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.options.notice.${category.name}")) {
            Text("Change ${category.label}")
        }
        }
    }
}

private fun channelStatus(appEnabled: Boolean, importance: Int?): String = when {
    !appEnabled -> "Android is blocking notifications from Chunks."
    importance == NotificationManager.IMPORTANCE_NONE -> "This notification channel is blocked in Android settings."
    importance == null -> "Android creates this channel when it is first used."
    importance < NotificationManager.IMPORTANCE_DEFAULT -> "Android shows these silently."
    else -> "Android shows these with sound."
}
