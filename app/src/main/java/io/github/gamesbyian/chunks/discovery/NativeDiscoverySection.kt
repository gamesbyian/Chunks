package io.github.gamesbyian.chunks.discovery

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.CombinedReadOnlyProtocolAdmission
import io.github.gamesbyian.chunks.DisclosureHeading
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.RememberedRemoteProtocolProfiles
import io.github.gamesbyian.chunks.RemoteBackgroundMonitor
import io.github.gamesbyian.chunks.RemoteCredentialLock
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.privacy.SecureWindowFlag
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.privacy.TransferPrivacyVisibility
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentNativeDiscovery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun NativeDiscoverySection(gate: DiscoveryGate, profiles: List<RememberedRemoteProtocolProfiles.Profile>) {
    val activity = LocalActivity.current
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val policy = TransferPrivacyPolicyStore.revision
    val decisions = profiles.filter(RemoteBackgroundMonitor::eligible).mapNotNull { profile ->
        val exact = CombinedReadOnlyProtocolAdmission.accountPrivacyScope(profile.backend, profile.id)
            ?: return@mapNotNull null
        profile to TransferPrivacyVisibility.current(context, activity, exact)
    }
    val visible = decisions.filter { it.second.mayShow }.map { it.first }
    val liveProfiles by rememberUpdatedState(visible)
    if (visible.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    var choice by remember(visible) { mutableStateOf(visible.firstOrNull()?.takeIf { visible.size == 1 }) }
    var includeFeedItems by remember(choice, visibility, lifecycle, policy) { mutableStateOf(false) }
    val operation = remember(choice, visibility, lifecycle, policy, open, includeFeedItems) { mutableStateOf<Job?>(null) }
    var checkedJob by operation
    val checking = checkedJob != null
    DisposableEffect(operation) { onDispose { operation.value?.cancel() } }
    SecureWindowFlag.Protect(activity, open && decisions.any { it.first == choice && it.second.needsSecureWindow })
    var observed by remember(choice, visibility, lifecycle, policy, includeFeedItems) { mutableStateOf<QBittorrentNativeDiscovery?>(null) }
    var failure by remember(choice, visibility, lifecycle, policy, includeFeedItems) { mutableStateOf(false) }
    val liveChoice by rememberUpdatedState(choice)
    val active by rememberUpdatedState(open)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        DisclosureHeading(tr("native_discovery.title", "Search sources and feed rules on a client"), open) { open = !open }
        if (open) {
            Text(tr("native_discovery.scope", "See the search plug-ins and feed rules set up on qBittorrent. qBittorrent runs its own rules even when Chunks is closed."))
            if (visible.size > 1) for (profile in visible) {
                FilterChip(choice == profile, { choice = profile }, { Text(profile.label) }, enabled = !checking)
            }
            val profile = choice
            if (profile != null) FilterChip(includeFeedItems, { includeFeedItems = !includeFeedItems }, {
                Text(tr("native_discovery.include_feed_items", "Include feed items"))
            }, enabled = !checking)
            if (profile != null) OutlinedButton(onClick = {
                val ticket = gate.begin() ?: return@OutlinedButton
                if (checking) return@OutlinedButton
                val credentialEpoch = RemoteCredentialLock.capture()
                val requestedFeedItems = includeFeedItems
                fun current() = active && liveChoice == profile && profile in liveProfiles &&
                    gate.stillAllowed(ticket) && !DiscoveryResults.changingEnabled.value &&
                    RemoteCredentialLock.current(credentialEpoch) && TransferPrivacyRuntime.visibilityRevision == visibility &&
                    TransferPrivacyRuntime.lifecycleRevision == lifecycle && TransferPrivacyPolicyStore.revision == policy
                observed = null
                failure = false
                checkedJob = scope.launch {
                    try {
                        val report = withContext(Dispatchers.IO) {
                            if (!current() || RemoteBackgroundMonitor.savedClients(context).singleOrNull { it.id == profile.id } != profile)
                                return@withContext null
                            withTimeoutOrNull(15_000) {
                                QBittorrentClient(profile.credentials).nativeDiscovery(requestedFeedItems, ::current)
                            }
                        }
                        if (current()) {
                            observed = report
                            failure = report == null
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (current()) failure = true
                    } finally { checkedJob = null }
                }
            }, enabled = !checking, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("native_discovery.check_on", "Check on {client}", profile.label))
            }
            if (checking) Text(tr("native_discovery.checking", "Checking the client…"),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (failure) Text(tr("native_discovery.refused", "Chunks couldn’t check this client. Check its connection and try again."))
            observed?.let { NativeDiscoveryReport(it, includeFeedItems) }
        }
    }
}

@Composable
private fun NativeDiscoveryReport(report: QBittorrentNativeDiscovery, includeFeedItems: Boolean) {
    val unknown = tr("native_discovery.unavailable", "Couldn’t read this section from the client.")
    fun switch(row: QBittorrentNativeDiscovery.Switch) = if (row.enabled)
        tr("native_discovery.enabled", "{name} · enabled", row.name)
    else tr("native_discovery.disabled", "{name} · disabled", row.name)
    NativeDiscoveryEntries(tr("native_discovery.plugins", "Search plug-ins"), report.plugins?.map(::switch),
        tr("native_discovery.no_plugins", "No search plug-ins are installed."), unknown)
    Text(tr("native_discovery.feeds", "Feeds on the client"), style = MaterialTheme.typography.titleSmall)
    val feeds = report.feeds
    if (feeds == null) Text(unknown)
    else if (feeds.isEmpty()) Text(tr("native_discovery.no_feeds", "No feeds are set up."))
    else for (feed in feeds) NativeFeed(feed, includeFeedItems)
    NativeDiscoveryEntries(tr("native_discovery.rules", "Rules on the client"), report.rules?.map(::switch),
        tr("native_discovery.no_rules", "No feed rules are set up."), unknown)
}

@Composable
private fun NativeDiscoveryEntries(title: String, entries: List<String>?, empty: String, unknown: String) {
    Text(title, style = MaterialTheme.typography.titleSmall)
    if (entries.isNullOrEmpty()) Text(if (entries == null) unknown else empty)
    else entries.forEach { Text(it) }
}

@Composable
private fun NativeFeed(feed: QBittorrentNativeDiscovery.Feed, includeFeedItems: Boolean) {
    if (!includeFeedItems) {
        Text(feed.name)
        return
    }
    var expanded by remember(feed) { mutableStateOf(false) }
    DisclosureHeading(feed.name, expanded) { expanded = !expanded }
    if (!expanded) return
    val items = feed.items
    if (items == null) {
        Text(tr("native_discovery.no_feed_compatibility", "The client didn’t provide feed items."))
        return
    }
    when {
        items.error -> Text(tr("native_discovery.feed_error", "The client couldn’t refresh this feed."))
        items.updating -> Text(tr("native_discovery.feed_updating", "The client is refreshing this feed."))
        items.titles.isEmpty() -> Text(tr("native_discovery.no_feed_items", "This feed has no items."))
    }
    items.titles.forEach { Text(it) }
    if (items.more) Text(tr("native_discovery.more_feed_items", "More items are available on the client."))
}
