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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class AppNotificationStatus(
    val appEnabled: Boolean,
    val deviceDownloadsImportance: Int?,
    val ruleImportance: Map<LocalCompletionWatches.Event, Int?>,
    val discoveryImportance: Int?,
    val discoveryEnabled: Boolean,
    val watch: DiscoveryWatchStore.Settings
)

private fun notificationStatus(context: Context): AppNotificationStatus {
    val manager = context.getSystemService(NotificationManager::class.java)
    return AppNotificationStatus(manager?.areNotificationsEnabled() == true,
        manager?.getNotificationChannel(LocalEngineService.CHANNEL_ID)?.importance,
        LocalCompletionWatches.Event.entries.associateWith { manager?.getNotificationChannel(it.channelId)?.importance },
        manager?.getNotificationChannel(DiscoveryWatch.CHANNEL_ID)?.importance,
        DiscoveryRuntime.gate(context).enabled, DiscoveryWatchStore(context).settings())
}

@Composable
internal fun AppNotificationOptions(resumeTick: Int, onDiscover: (() -> Unit)?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember(context) { mutableStateOf<AppNotificationStatus?>(null) }
    var saving by remember { mutableStateOf(false) }
    var editRevision by remember { mutableStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(context, resumeTick) {
        val beforeRead = editRevision
        val observed = withContext(Dispatchers.IO) { notificationStatus(context) }
        if (!saving && editRevision == beforeRead) status = observed
    }
    val current = status ?: run { Text("Reading Android notification settings…"); return }

    fun openAndroid(channel: String? = null) {
        val intent = if (channel == null) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        else Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, channel)
        message = try {
            context.startActivity(intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            null
        } catch (_: RuntimeException) { "Android notification settings could not be opened." }
    }

    Text(if (current.appEnabled) "Android allows notifications from Chunks." else "Notifications are disabled in Android settings.")
    OutlinedButton(onClick = { openAndroid() }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text("Open Android notification settings")
    }
    Text("Downloads on this device", style = MaterialTheme.typography.titleSmall)
    Text(channelStatus(current.appEnabled, current.deviceDownloadsImportance), style = MaterialTheme.typography.bodySmall)
    if (current.deviceDownloadsImportance != null) {
        OutlinedButton(onClick = { openAndroid(LocalEngineService.CHANNEL_ID) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Open download notification channel")
        }
    }

    LocalCompletionWatches.Event.entries.forEach { event ->
        Text(event.channelName, style = MaterialTheme.typography.titleSmall)
        val statusText = if (current.appEnabled && current.deviceDownloadsImportance == NotificationManager.IMPORTANCE_NONE)
            "Watched download notifications are held while the Downloads channel is blocked."
        else channelStatus(current.appEnabled, current.ruleImportance[event])
        Text(statusText, style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = {
            scope.launch {
                val opened = withContext(Dispatchers.IO) { LocalCompletionNotices.ensureNotificationChannel(context, event) }
                if (opened) openAndroid(event.channelId)
                else message = "Android could not open this notification channel."
            }
        }, modifier = Modifier.heightIn(min = 48.dp).testTag("chunks.options.notification_channel.${event.channelId}")) {
            Text("Manage ${event.channelName.lowercase()}")
        }
    }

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
        Switch(current.watch.notifyNewItems, onCheckedChange = null)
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
        Text("Manage feed checks in Discover")
    }
    message?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

private fun channelStatus(appEnabled: Boolean, importance: Int?): String = when {
    !appEnabled -> "Android is blocking notifications from Chunks."
    importance == NotificationManager.IMPORTANCE_NONE -> "This notification channel is blocked in Android settings."
    importance == null -> "Android creates this channel when it is first used."
    else -> "Android allows this notification channel."
}
