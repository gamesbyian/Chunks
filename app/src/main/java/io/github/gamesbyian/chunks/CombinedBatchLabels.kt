package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberBroadChangeGate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.ClientLabelField
import io.github.gamesbyian.chunks.rpc.ClientLabelText
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentRegisteredView
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One reviewed change: the exact job on its own client, and the labels it had. */
internal class BatchLabelStep(
    val name: String, val target: ProtocolMoveTarget, val client: TorrentClient, val hash: String, val field: ClientLabelField
)

internal class BatchLabelPlan(val label: String, val on: Boolean, val steps: List<BatchLabelStep>, val lines: List<String>)

/** O014: one label put on, or taken off, the selected transfers, each on its own client and one at a time. */
internal object BatchLabels {
    const val MAX_ROWS = 200

    /** Reads only. [category] picks qBittorrent's category instead of its tags. */
    suspend fun review(rows: List<UnifiedTransferObservation>, connections: Map<String, ProtocolMoveTarget>, label: String,
                       on: Boolean, category: Boolean): BatchLabelPlan {
        val clients = mutableMapOf<String, TorrentClient?>()
        val steps = mutableListOf<BatchLabelStep>()
        val lines = rows.map { row ->
            val target = connections[row.key.environment.value]
            val client = target?.let { found -> clients.getOrPut(found.id) { orNull { found.createOperations().client } } }
            val job = client?.let { jobOn(it, row) }
            val field = job?.let { (owner, hash) -> orNull { owner.labels(hash) } }
                ?.let { fields -> fields.singleOrNull() ?: fields.firstOrNull { it.single == category } }
            val problem = when {
                target == null || client == null -> "Its client is not connected."
                !client.reportsLabels -> "${target.label} has no labels of its own."
                job == null || field == null || !target.ownerCurrent() -> "Its labels could not be read."
                else -> field.locked ?: (if (on) ClientLabelText.problem(field, label) else null)
                    ?: if (on == (label in field.values)) (if (on) "It already has this ${field.word}." else "It does not have this ${field.word}.") else null
            }
            if (problem != null || target == null || job == null || field == null) "${row.displayName}: not changed. ${problem.orEmpty()}"
            else {
                steps += BatchLabelStep(row.displayName, target, job.first, job.second, field)
                "${row.displayName} on ${target.label}: " + when {
                    !on -> "takes off this ${field.word}."
                    field.single && field.values.isNotEmpty() -> "${field.word} changes from ${field.values.single()}."
                    else -> "gets this ${field.word}."
                } + if (on && field.creates(label)) " It is created there first, without a folder or rules." else ""
            }
        }
        return BatchLabelPlan(label, on, steps, lines)
    }

    /** What was refused before it was sent is reported and passed over. The first change that is not confirmed ends the batch. */
    suspend fun run(plan: BatchLabelPlan, current: () -> Boolean, waitMs: Long = 500): List<String> {
        val problems = mutableListOf<String>()
        var confirmed = 0
        for ((index, step) in plan.steps.withIndex()) {
            if (!current() || !step.target.ownerCurrent()) {
                problems += "The connection or this view changed. ${plan.steps.size - index} not sent."
                break
            }
            val result = withContext(Dispatchers.IO) {
                RemoteLabels.change(step.client, step.target.id, step.hash, step.field, plan.label, plan.on, waitMs)
            }
            if (result == RemotePeerBans.Result.Verified) { confirmed++; continue }
            problems += step.name + ": " + RemotePeerBans.describe(result, step.target.label, "")
            if (result !is RemotePeerBans.Result.Refused) {
                if (index < plan.steps.lastIndex) problems += "The batch stopped here. ${plan.steps.lastIndex - index} not sent."
                break
            }
        }
        return listOf("Labels confirmed on $confirmed of ${plan.steps.size} transfers.") + problems
    }

    /** A v2 or hybrid qBittorrent job is changed only while its exact registration is still listed. */
    internal fun jobOn(client: TorrentClient, row: UnifiedTransferObservation): Pair<TorrentClient, String>? {
        val registration = row.qbittorrentRegistration
        return when {
            registration != null -> (client as? QBittorrentClient)?.let { QBittorrentRegisteredView(it, registration) to registration.locator }
            row.localIdentityUnresolved || !Regex("[0-9a-f]{40}").matches(row.key.infoHash) -> null
            else -> client to row.key.infoHash
        }
    }

    private suspend fun <T> orNull(read: suspend () -> T?): T? = try {
        withContext(Dispatchers.IO) { read() }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }
}

/** A label for the selected remote transfers: one read-only review, then one separate consent. */
@Composable
internal fun CombinedBatchLabels(
    selected: List<UnifiedTransferObservation>, known: List<String>, offersCategory: Boolean, enabled: Boolean,
    connections: () -> List<ProtocolMoveTarget>, scope: CoroutineScope, current: () -> Boolean,
    onRunning: (Boolean) -> Unit, onDone: (List<String>, Set<String>) -> Unit
) {
    if (selected.isEmpty()) return
    val keys = selected.mapTo(mutableSetOf()) { it.key }
    var typed by remember { mutableStateOf("") }
    var category by remember { mutableStateOf(false) }
    var reading by remember(keys) { mutableStateOf(false) }
    var plan by remember(keys) { mutableStateOf<BatchLabelPlan?>(null) }
    val reader = rememberCoroutineScope()
    val shown = plan
    fun review(on: Boolean) {
        reading = true
        reader.launch {
            try {
                plan = BatchLabels.review(selected, connections().associateBy { it.id }, typed.trim(), on, category).takeIf { current() }
            } finally { reading = false }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (shown == null) BatchLabelChoice(typed, { typed = it }, known, offersCategory, category, { category = it },
            enabled && !reading, selected.size <= BatchLabels.MAX_ROWS, ::review)
        else BatchLabelReview(shown, enabled, onCancel = { plan = null }) {
            plan = null
            onRunning(true)
            scope.launch {
                try {
                    onDone(BatchLabels.run(shown, current), shown.steps.mapTo(mutableSetOf()) { it.target.id })
                } finally { onRunning(false) }
            }
        }
        if (reading) Text("Reading the labels on each client…", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BatchLabelChoice(
    typed: String, onTyped: (String) -> Unit, known: List<String>, offersCategory: Boolean, category: Boolean,
    onCategory: (Boolean) -> Unit, enabled: Boolean, fits: Boolean, review: (Boolean) -> Unit
) {
    val button = Modifier.heightIn(min = 48.dp)
    Text("Labels on the clients", style = MaterialTheme.typography.titleSmall)
    if (!fits) { Text("Select up to ${BatchLabels.MAX_ROWS} transfers to change their labels together."); return }
    OutlinedTextField(value = typed, onValueChange = onTyped, singleLine = true, enabled = enabled, label = { Text("Label") },
        modifier = Modifier.fillMaxWidth().testTag("$BATCH_LABELS_TAG.label"))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        known.take(MAX_KNOWN_SHOWN).forEach { label ->
            FilterChip(selected = typed.trim() == label, enabled = enabled, modifier = button, onClick = { onTyped(label) }, label = { Text(label) })
        }
        if (offersCategory) FilterChip(selected = category, enabled = enabled, modifier = button.testTag("$BATCH_LABELS_TAG.category"),
            onClick = { onCategory(!category) }, label = { Text("Use the category on qBittorrent, not a tag") })
    }
    ResponsiveActionGroup { actionModifier ->
        val ready = enabled && typed.isNotBlank()
        OutlinedButton(onClick = { review(true) }, enabled = ready,
            modifier = actionModifier.heightIn(min = 48.dp).testTag("$BATCH_LABELS_TAG.add")) { Text("Add label…") }
        OutlinedButton(onClick = { review(false) }, enabled = ready,
            modifier = actionModifier.heightIn(min = 48.dp).testTag("$BATCH_LABELS_TAG.remove")) { Text("Take off label…") }
    }
}

@Composable
private fun BatchLabelReview(plan: BatchLabelPlan, enabled: Boolean, onCancel: () -> Unit, onConfirm: () -> Unit) {
    val changes = plan.steps.isNotEmpty()
    val confirmBroadChange = rememberBroadChangeGate()
    Text(if (!changes) "Nothing here can change now." else (if (plan.on) "Add" else "Take off") + " “${plan.label}” on " +
        "${plan.steps.size} of ${plan.lines.size} transfers, one at a time. The first unconfirmed result stops the batch.",
        style = MaterialTheme.typography.bodyMedium)
    plan.lines.take(20).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (plan.lines.size > 20) Text("and ${plan.lines.size - 20} more", style = MaterialTheme.typography.bodySmall)
    ResponsiveActionGroup { actionModifier ->
        if (changes) Button(onClick = { confirmBroadChange(plan.steps.size, onConfirm) }, enabled = enabled,
            modifier = actionModifier.heightIn(min = 48.dp).testTag("$BATCH_LABELS_TAG.confirm")) { Text("Confirm label change") }
        OutlinedButton(onClick = onCancel, modifier = actionModifier.heightIn(min = 48.dp)) { Text(if (changes) "Cancel" else "Close") }
    }
}

internal const val BATCH_LABELS_TAG = "chunks.batch_labels"
private const val MAX_KNOWN_SHOWN = 12
