package io.github.gamesbyian.chunks

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class LocalCompletionObservation(
    val status: LocalTransferStatus,
    val selectedFiles: List<Int>,
    val verifiedFilesComplete: Boolean
)

/** Same bounded native wanted set and piece-granular file reads used by Local file tools. */
internal fun LocalTorrentEngine.observeCompletion(infoHash: String, token: String): LocalCompletionObservation? {
    if (token.isBlank()) return null
    val inventory = readVerifiedFileInventory(infoHash)?.takeIf { it.status.nativeReviewToken == token } ?: return null
    val selected = inventory.files.filter { it.wanted }.takeIf { it.isNotEmpty() } ?: return null
    return LocalCompletionObservation(inventory.status, selected.map { it.index },
        verifiedFilesComplete = selected.all { it.doneBytes == it.sizeBytes })
}

/** One-shot opt-ins for an exact running Local job. Process restart drops all subscriptions. */
internal class LocalCompletionWatches(private val capacity: Int = 32) {
    data class Key(val hash: String, val generation: String)
    enum class Outcome { WATCHING, DELIVERED, DELIVERY_BLOCKED, FILES_CHANGED, FILES_UNVERIFIED, STOPPED }

    private data class Watch(val wantedBytes: Long, val files: List<Int>, val outcome: Outcome)

    private val watches = LinkedHashMap<Key, Watch>()
    private val state = MutableStateFlow<Map<Key, Outcome>>(emptyMap())
    val outcomes = state.asStateFlow()

    @Synchronized fun watch(status: LocalTransferStatus, files: List<Int>): Boolean {
        if (!canWatch(status) || files.isEmpty()) return false
        val key = key(status)
        if (watches[key]?.outcome == Outcome.WATCHING) return true
        if (key !in watches && watches.size >= capacity) {
            val finished = watches.entries.firstOrNull { it.value.outcome != Outcome.WATCHING }?.key ?: return false
            watches.remove(finished)
        }
        watches[key] = Watch(status.wantedBytes, files.toList(), Outcome.WATCHING)
        publish()
        return true
    }

    @Synchronized fun cancel(key: Key) {
        watches.remove(key)
        publish()
    }

    fun observe(
        rows: List<LocalTransferStatus>,
        readCompletion: (Key) -> LocalCompletionObservation?,
        deliver: (Int) -> Boolean
    ) {
        val candidates = synchronized(this) {
            if (watches.isEmpty()) return
            val rowsByKey = rows.groupBy(::key)
            watches.keys.retainAll(rowsByKey.keys)
            val pending = LinkedHashMap<Key, Watch>()
            for ((key, watch) in watches) {
                if (watch.outcome != Outcome.WATCHING) continue
                val row = rowsByKey.getValue(key).singleOrNull() ?: continue
                val outcome = when {
                    row.wantedBytes != watch.wantedBytes -> Outcome.FILES_CHANGED
                    completed(row) -> {
                        pending[key] = watch
                        continue
                    }
                    row.stopped -> Outcome.STOPPED
                    else -> continue
                }
                watches[key] = watch.copy(outcome = outcome)
            }
            publish()
            pending
        }
        if (candidates.isEmpty()) return
        // Native verification can block. A person can cancel while it is in flight.
        val evidence = candidates.mapValues { (key) ->
            try { readCompletion(key) } catch (_: Exception) { null }
        }
        synchronized(this) {
            val ready = ArrayList<Key>()
            for ((key, watch) in candidates) {
                if (watches[key] !== watch) continue
                val current = evidence.getValue(key)
                val outcome = when {
                    current == null || key(current.status) != key -> Outcome.FILES_UNVERIFIED
                    current.selectedFiles != watch.files || current.status.wantedBytes != watch.wantedBytes ->
                        Outcome.FILES_CHANGED
                    !completed(current.status) || !current.verifiedFilesComplete -> continue
                    else -> {
                        ready += key
                        Outcome.DELIVERY_BLOCKED
                    }
                }
                watches[key] = watch.copy(outcome = outcome)
            }
            if (ready.isNotEmpty() && deliver(ready.size)) ready.forEach { key ->
                val watch = watches[key] ?: return@forEach
                if (watch.outcome == Outcome.DELIVERY_BLOCKED) watches[key] = watch.copy(outcome = Outcome.DELIVERED)
            }
            publish()
        }
    }

    private fun publish() {
        state.value = watches.mapValues { it.value.outcome }
    }

    companion object {
        fun key(status: LocalTransferStatus) = Key(status.infoHash, status.nativeReviewToken)

        fun canWatch(status: LocalTransferStatus): Boolean =
            status.nativeReviewToken.isNotBlank() && status.metadataKnown &&
                status.state == LocalTransferState.DOWNLOADING && !status.stopped && !status.stopsAfterCheck &&
                status.error == null && status.wantedBytes > 0 && status.doneBytes in 0 until status.wantedBytes

        private fun completed(status: LocalTransferStatus): Boolean =
            status.metadataKnown && !status.stopsAfterCheck && status.error == null &&
                (status.state == LocalTransferState.FINISHED || status.state == LocalTransferState.SEEDING) &&
                status.wantedBytes > 0 && status.doneBytes == status.wantedBytes && status.progressPpm == 1_000_000
    }
}

internal object LocalCompletionNotices {
    val watches = LocalCompletionWatches()
    private const val NOTICE_ID = 4129

    fun allowed(context: Context): Boolean = try {
        val manager = context.getSystemService(NotificationManager::class.java)
        TransferPrivacyPolicyStore(context).mode(TransferCollectionStore.LOCAL_ENGINE_SCOPE) == TransferLockMode.NEVER &&
            manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(LocalEngineService.CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
    } catch (_: RuntimeException) {
        false
    }

    fun observe(
        context: Context,
        rows: List<LocalTransferStatus>,
        readCompletion: (LocalCompletionWatches.Key) -> LocalCompletionObservation?
    ) = watches.observe(rows, readCompletion) deliver@{ count ->
            if (!allowed(context)) return@deliver false
            try {
                val open = PendingIntent.getActivity(context, 0,
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                context.getSystemService(NotificationManager::class.java).notify(NOTICE_ID,
                    Notification.Builder(context, LocalEngineService.CHANNEL_ID)
                        .setContentTitle("Chunks download finished")
                        .setContentText(if (count == 1) "The selected files finished downloading."
                            else "$count watched downloads finished.")
                        .setSmallIcon(android.R.drawable.stat_sys_download_done)
                        .setVisibility(Notification.VISIBILITY_SECRET)
                        .setContentIntent(open).setAutoCancel(true).build())
                true
            } catch (_: RuntimeException) { false }
        }
}

@Composable
internal fun LocalCompletionNoticePanel(
    shown: LocalTransferStatus,
    current: Boolean,
    readSelection: () -> LocalCompletionObservation?
) {
    val context = LocalContext.current.applicationContext
    val key = LocalCompletionWatches.key(shown)
    val outcomes by LocalCompletionNotices.watches.outcomes.collectAsState()
    val latestCurrent by rememberUpdatedState(current)
    val latestKey by rememberUpdatedState(key)
    val scope = rememberCoroutineScope()
    var pending by remember(key) { mutableStateOf(false) }
    var notice by remember(key) { mutableStateOf<String?>(null) }
    val outcome = outcomes[key]
    val canWatch = current && LocalCompletionWatches.canWatch(shown)
    if (outcome == null && !canWatch) return

    if (outcome == LocalCompletionWatches.Outcome.WATCHING) {
        Text("Watching this download while its current engine session runs.",
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { LocalCompletionNotices.watches.cancel(key) },
            modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel completion notice") }
    } else {
        val result = when (outcome) {
            LocalCompletionWatches.Outcome.DELIVERED -> "Completion notice sent."
            LocalCompletionWatches.Outcome.DELIVERY_BLOCKED -> "Download finished. The completion notice could not be posted."
            LocalCompletionWatches.Outcome.FILES_CHANGED -> "The selected files changed. Review the download before watching again."
            LocalCompletionWatches.Outcome.FILES_UNVERIFIED -> "The current file selection could not be verified."
            LocalCompletionWatches.Outcome.STOPPED -> "The download stopped before completing."
            else -> null
        }
        result?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (canWatch) OutlinedButton(enabled = !pending, modifier = Modifier.heightIn(min = 48.dp), onClick = {
            if (pending) return@OutlinedButton
            pending = true
            notice = null
            scope.launch {
                try {
                    val (allowed, selection) = withContext(Dispatchers.IO) {
                        val authorized = LocalCompletionNotices.allowed(context)
                        authorized to if (authorized) readSelection() else null
                    }
                    notice = when {
                        !allowed -> "Completion notices need Android notifications and visible transfer activity."
                        !latestCurrent || latestKey != key || selection == null ||
                            LocalCompletionWatches.key(selection.status) != key ->
                            "The download changed. Refresh before watching."
                        LocalCompletionNotices.watches.watch(selection.status, selection.selectedFiles) -> null
                        else -> "Could not watch this download."
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    notice = "Could not verify the current download."
                } finally {
                    pending = false
                }
            }
        }) { Text("Notify when selected files finish") }
    }
    notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}
