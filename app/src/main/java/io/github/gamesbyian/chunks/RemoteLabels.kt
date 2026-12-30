package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.rpc.AssignedClientLabels
import io.github.gamesbyian.chunks.rpc.ClientLabelField
import io.github.gamesbyian.chunks.rpc.ClientLabelRefusedException
import io.github.gamesbyian.chunks.rpc.ClientLabelText
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** O014: one change of a transfer's own label on its client: a fresh equal read, one write, then a read that must show it. */
internal object RemoteLabels {
    suspend fun change(client: TorrentClient, environment: String?, hash: String, shown: ClientLabelField, label: String,
                       on: Boolean, waitMs: Long = 500): RemotePeerBans.Result {
        val fresh = read(client, hash, shown.word)
            ?: return RemotePeerBans.Result.Refused("The labels could not be read, so nothing was changed.")
        if (fresh.single != shown.single || fresh.values.toSet() != shown.values.toSet())
            return RemotePeerBans.Result.Refused("The labels changed since they were shown. Check them again; nothing was changed.")
        fresh.locked?.let { return RemotePeerBans.Result.Refused(it) }
        if (on) ClientLabelText.problem(fresh, label)?.let { return RemotePeerBans.Result.Refused(it) }
        if (on == (label in fresh.values)) return RemotePeerBans.Result.Refused("It is already set that way. Nothing was changed.")
        val wanted = fresh.with(label, on).toSet()
        return TransferActionLog.remote(environment, hash, TransferActionKind.LABELS, ::recorded) { beforeWrite ->
            beforeWrite()
            val lost = try {
                client.changeLabel(hash, fresh, label, on)
                false
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (refused: ClientLabelRefusedException) {
                return@remote RemotePeerBans.Result.Refused(refused.reason)
            } catch (_: ClientRefusedException) {
                return@remote RemotePeerBans.Result.Refused("The remote client refused the change.")
            } catch (_: Exception) {
                true
            }
            confirm(client, hash, fresh, wanted, lost, waitMs)
        }
    }

    private suspend fun confirm(client: TorrentClient, hash: String, before: ClientLabelField, wanted: Set<String>, lost: Boolean,
                                waitMs: Long): RemotePeerBans.Result {
        var last: Set<String>? = null
        repeat(8) { attempt ->
            if (attempt > 0) delay(waitMs)
            last = try {
                val values = if (client is AssignedClientLabels) client.assignedLabelValues(hash, before.word)
                    else read(client, hash, before.word)?.values
                values?.toSet() ?: last
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                last
            }
            if (last == wanted) return RemotePeerBans.Result.Verified
        }
        val unchanged = last == before.values.toSet()
        return when {
            last == null || lost && unchanged -> RemotePeerBans.Result.Uncertain
            unchanged -> RemotePeerBans.Result.NotConfirmed("The remote client answered, but its labels have not changed.")
            else -> RemotePeerBans.Result.NotConfirmed("The labels changed, but not in exactly the way that was asked. Check them again.")
        }
    }

    private suspend fun read(client: TorrentClient, hash: String, word: String): ClientLabelField? = try {
        client.labels(hash)?.singleOrNull { it.word == word }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    private fun recorded(result: RemotePeerBans.Result) = when (result) {
        RemotePeerBans.Result.Verified -> TransferActionResult.VERIFIED
        is RemotePeerBans.Result.NotConfirmed -> TransferActionResult.ACCEPTED
        RemotePeerBans.Result.Uncertain -> TransferActionResult.UNCERTAIN
        is RemotePeerBans.Result.Refused -> TransferActionResult.REFUSED
    }
}

/** Details on a remote client: the client's own category, tags or label for this transfer, on request. */
@Composable
internal fun RemoteDetailsLabels(hash: String, clientLabel: String, environment: String?, current: Boolean, client: TorrentClient) {
    if (!client.reportsLabels) return
    val scope = rememberCoroutineScope()
    var request by remember(hash, client) { mutableIntStateOf(0) }
    var busy by remember(hash, client) { mutableStateOf(false) }
    var fields by remember(hash, client) { mutableStateOf<List<ClientLabelField>?>(null) }
    var message by remember(hash, client) { mutableStateOf<String?>(null) }
    LaunchedEffect(hash, client, request) {
        if (request == 0) return@LaunchedEffect
        busy = true
        var failed = false
        fields = withContext(Dispatchers.IO) {
            try { client.labels(hash) } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { failed = true; null }
        }
        if (fields == null) message = if (failed) "The labels could not be read from $clientLabel." else "$clientLabel does not report labels."
        busy = false
    }
    fun change(field: ClientLabelField, label: String, on: Boolean) {
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { RemoteLabels.change(client, environment, hash, field, label, on) }
            message = RemotePeerBans.describe(result, clientLabel, "$clientLabel now shows the ${field.word} as you set it.")
            request++
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { message = null; request++ }, enabled = current && !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(LABELS_TAG)) {
            Text(if (fields == null) "Show labels on $clientLabel" else "Show labels again")
        }
        fields?.forEach { LabelField(it, clientLabel, current && !busy) { label, on -> change(it, label, on) } }
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$LABELS_TAG.message")) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LabelField(field: ClientLabelField, clientLabel: String, enabled: Boolean, change: (String, Boolean) -> Unit) {
    val noun = field.word
    var typed by remember(field) { mutableStateOf("") }
    var all by remember(field) { mutableStateOf(false) }
    val editable = enabled && field.locked == null
    val button = Modifier.heightIn(min = 48.dp)
    Text(if (field.values.isEmpty()) "This transfer has no $noun on $clientLabel." else "Tap a selected $noun to take it off.",
        style = MaterialTheme.typography.bodyMedium)
    field.locked?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    val others = field.known.filter { it !in field.values }
    val shown = field.values + if (all) others else others.take(MAX_LABELS_SHOWN)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        shown.forEach { label ->
            FilterChip(selected = label in field.values, enabled = editable, modifier = button,
                onClick = { change(label, label !in field.values) }, label = { Text(label) })
        }
    }
    if (shown.size < field.values.size + others.size) OutlinedButton(onClick = { all = true }, modifier = button) {
        Text("Show ${others.size - MAX_LABELS_SHOWN} more")
    }
    val label = typed.trim()
    val problem = if (label.isEmpty()) null else ClientLabelText.problem(field, label)
    OutlinedTextField(value = typed, onValueChange = { typed = it }, singleLine = true, enabled = editable, isError = problem != null,
        label = { Text("New $noun") }, modifier = Modifier.fillMaxWidth().testTag("$LABELS_TAG.new.$noun"))
    if (problem != null) Text(problem, style = MaterialTheme.typography.bodySmall)
    else if (label.isNotEmpty() && field.creates(label))
        Text("$clientLabel gets this new $noun first, without a folder or rules.", style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { change(label, true) }, enabled = editable && label.isNotEmpty() && problem == null, modifier = button) {
        Text(if (field.single) "Set $noun" else "Add $noun")
    }
}

internal const val LABELS_TAG = "chunks.protocol.labels"
private const val MAX_LABELS_SHOWN = 20
