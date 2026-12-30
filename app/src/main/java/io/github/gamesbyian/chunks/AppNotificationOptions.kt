package io.github.gamesbyian.chunks

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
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
import io.github.gamesbyian.chunks.discovery.DiscoveryWatch
import io.github.gamesbyian.chunks.discovery.DiscoveryWatchStore
import io.github.gamesbyian.chunks.discovery.FeedIntakeNotice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Every notification category Chunks has, apart from Discovery's, which also has a switch of its own here. */
internal enum class NoticeCategory(val channel: String, val label: String, val about: String) {
    STATUS(LocalEngineService.CHANNEL_ID, "Downloads on this device", "The status shown while Chunks downloads or shares."),
    FINISHED(LocalNoticeChannel.FINISHED.id, LocalNoticeChannel.FINISHED.label, "Downloads you chose to be told about in Automation."),
    PROBLEMS(LocalNoticeChannel.PROBLEMS.id, LocalNoticeChannel.PROBLEMS.label,
        "Errors you chose to be told about, and downloads paused for space, a data limit or Android's time limit."),
    REMOTE(RemoteBackgroundMonitor.CHANNEL_ID, "Remote client monitoring", "Background checks you turned on for a saved client."),
    WATCHED(WatchedFolderNotice.CHANNEL, "Watched folder", "New files waiting for review."),
    FEEDS(FeedIntakeNotice.CHANNEL, "Automatic feed adds", "Transfers a feed rule added.")
}

private data class AppNotificationStatus(
    val appEnabled: Boolean,
    /** Android's importance for each category; a category Android has not created yet is missing. */
    val importance: Map<NoticeCategory, Int>,
    val discoveryImportance: Int?,
    val discoveryEnabled: Boolean,
    val watch: DiscoveryWatchStore.Settings
)

private fun notificationStatus(context: Context): AppNotificationStatus {
    val manager = context.getSystemService(NotificationManager::class.java)
    val channels = manager?.let(LocalNoticeChannel::ensure).orEmpty()
    return AppNotificationStatus(manager?.areNotificationsEnabled() == true,
        NoticeCategory.entries.mapNotNull { category ->
            channels[category.channel]?.let { category to it } }.toMap(),
        channels[DiscoveryWatch.CHANNEL_ID],
        DiscoveryRuntime.gate(context).enabled, DiscoveryWatchStore(context).settings())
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
        if (!saving && editRevision == beforeRead) status = observed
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
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = current.watch.notifyNewItems,
        enabled = !saving, role = Role.Switch, onValueChange = { enabled ->
            if (saving) return@toggleable
            saving = true
            editRevision++
            scope.launch {
                try {
                    val (confirmed, fresh) = withContext(Dispatchers.IO) {
                        DiscoveryWatchStore(context).setNotifications(enabled) to notificationStatus(context)
                    }
                    status = fresh
                    message = if (confirmed) null else "The feed alert preference could not be confirmed."
                } finally { saving = false }
            }
        }).testTag("chunks.options.discovery_notifications"), verticalAlignment = Alignment.CenterVertically) {
        Text("Notify about new feed items", modifier = Modifier.weight(1f))
        ChunksSwitch(identity = "feed-alerts", checked = current.watch.notifyNewItems, onCheckedChange = null)
    }
    Text(when {
        !current.discoveryEnabled || !current.watch.enabled -> "Feed alerts wait until Discovery and background checks are enabled."
        !current.watch.notifyNewItems -> "New items will be available to review in Discover."
        else -> channelStatus(current.appEnabled, current.discoveryImportance)
    }, style = MaterialTheme.typography.bodySmall)
    if (current.discoveryImportance != null) {
        OutlinedButton(onClick = { openAndroid(DiscoveryWatch.CHANNEL_ID) }, modifier = Modifier.heightIn(min = 48.dp)) {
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
private fun NoticeCategories(appEnabled: Boolean, importance: Map<NoticeCategory, Int>, open: (String) -> Unit) {
    NoticeCategory.entries.forEach { category ->
        SettingsCard {
        Text(category.label, style = MaterialTheme.typography.titleSmall)
        Text(category.about + " " + channelStatus(appEnabled, importance[category]), style = MaterialTheme.typography.bodySmall)
        if (importance[category] != null) OutlinedButton(onClick = { open(category.channel) },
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

internal fun openNotificationSettings(context: Context, channel: String?): String? = try {
    val intent = if (channel == null) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        else Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, channel)
    context.startActivity(intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
    null
} catch (_: RuntimeException) { "Android notification settings could not be opened." }
