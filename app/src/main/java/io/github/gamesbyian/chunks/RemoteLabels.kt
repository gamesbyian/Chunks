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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.rpc.AssignedClientLabels
import io.github.gamesbyian.chunks.rpc.ClientLabelField
import io.github.gamesbyian.chunks.rpc.ClientLabelText
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** O014: one change of a transfer's own label on its client: a fresh equal read, one write, then a read that must show it. */
internal object RemoteLabels {
    suspend fun change(client: TorrentClient, environment: String?, hash: String, shown: ClientLabelField, label: String,
                       on: Boolean, waitMs: Long = 500, ownerCurrent: (() -> Boolean)? = null): RemotePeerBans.Result {
        val fresh = read(client, hash, shown.word)
            ?: return RemotePeerBans.Result.Refused(tr("remote_labels.the_labels_could_not_be_read_so",
                "The labels could not be read, so nothing was changed."))
        if (fresh.single != shown.single || fresh.values.toSet() != shown.values.toSet())
            return RemotePeerBans.Result.Refused(tr("remote_labels.the_labels_changed_since_they_were_shown",
                "The labels changed since they were shown. Check them again; nothing was changed."))
        fresh.locked?.let { return RemotePeerBans.Result.Refused(it) }
        if (on) ClientLabelText.problem(fresh, label)?.let { return RemotePeerBans.Result.Refused(it) }
        if (on == (label in fresh.values)) return RemotePeerBans.Result.Refused(tr("remote_labels.it_is_already_set_that_way_nothing",
            "It is already set that way. Nothing was changed."))
        return ReviewedRemoteMetadataEdit.send(
            environment, hash, TransferActionKind.LABELS, ownerCurrent,
            fresh.values.toSet(), fresh.with(label, on).toSet(), waitMs,
            read = {
                val values = if (client is AssignedClientLabels) client.assignedLabelValues(hash, fresh.word)
                    else read(client, hash, fresh.word)?.values
                values?.toSet()
            }
        ) { client.changeLabel(hash, fresh, label, on) }
    }

    private suspend fun read(client: TorrentClient, hash: String, word: String): ClientLabelField? = try {
        client.labels(hash)?.singleOrNull { it.word == word }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }
}

/** Details on a remote client: the client's own category, tags or label for this transfer, on request. */
@Composable
internal fun RemoteDetailsLabels(hash: String, clientLabel: String, environment: String?, current: Boolean, client: TorrentClient, ownerCurrent: () -> Boolean) {
    if (!client.reportsLabels) return
    val scope = rememberCoroutineScope()
    val owner by rememberUpdatedState(ownerCurrent)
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
        if (fields == null) message = if (failed) tr("remote_labels.the_labels_could_not_be_read_from",
            "The labels could not be read from {clientLabel}.",
            clientLabel) else tr("remote_labels.does_not_report_labels",
            "{clientLabel} does not report labels.",
            clientLabel)
        busy = false
    }
    fun change(field: ClientLabelField, label: String, on: Boolean) {
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { RemoteLabels.change(client, environment, hash, field, label, on, ownerCurrent = { owner() }) }
            message = RemotePeerBans.describe(result, clientLabel, tr("remote_labels.now_shows_the_as_you_set_it",
                "{clientLabel} now shows the {word} as you set it.",
                clientLabel, field.word))
            request++
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { message = null; request++ }, enabled = current && !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(LABELS_TAG)) {
            Text(if (fields == null) tr("remote_labels.show_labels_on", "Show labels on {clientLabel}", clientLabel) else tr("remote_labels.show_labels_again", "Show labels again"))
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
    Text(if (field.values.isEmpty()) tr("remote_labels.this_transfer_has_no_on",
        "This transfer has no {noun} on {clientLabel}.",
        noun, clientLabel) else tr("remote_labels.tap_a_selected_to_take_it_off",
        "Tap a selected {noun} to take it off.",
        noun),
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
        Text(tr("remote_labels.show_more", "Show {othersCount} more", others.size - MAX_LABELS_SHOWN))
    }
    val label = typed.trim()
    val problem = if (label.isEmpty()) null else ClientLabelText.problem(field, label)
    OutlinedTextField(value = typed, onValueChange = { typed = it }, singleLine = true, enabled = editable, isError = problem != null,
        label = { Text(tr("remote_labels.new", "New {noun}", noun)) }, modifier = Modifier.fillMaxWidth().testTag("$LABELS_TAG.new.$noun"))
    if (problem != null) Text(problem, style = MaterialTheme.typography.bodySmall)
    else if (label.isNotEmpty() && field.creates(label))
        Text(tr("remote_labels.gets_this_new_first_without_a_folder",
            "{clientLabel} gets this new {noun} first, without a folder or rules.",
            clientLabel, noun), style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { change(label, true) }, enabled = editable && label.isNotEmpty() && problem == null, modifier = button) {
        Text(if (field.single) tr("remote_labels.set", "Set {noun}", noun) else tr("common.add_2", "Add {noun}", noun))
    }
}

internal const val LABELS_TAG = "chunks.protocol.labels"
private const val MAX_LABELS_SHOWN = 20
