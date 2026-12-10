package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import io.github.gamesbyian.chunks.model.LifecycleReply
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Optional history uses the already-authorized command boundary and never controls dispatch. */
internal class ProtocolCommandHistory(
    context: Context, private val scope: String, private val hash: String,
    private val kind: ProtocolOperationKind, private val current: () -> Boolean
) {
    private val store = TransferObservationHistoryStore(context)
    private var id: String? = null

    fun requested() {
        id = try { store.recordCommandRequest(scope, hash, kind, current) }
        catch (_: IllegalStateException) { null }
        catch (_: org.json.JSONException) { null }
        catch (_: SecurityException) { null }
    }

    fun completed(result: ClientOperationOutcome) {
        val outcome = if (!result.hash.equals(hash, true)) TransferObservationHistoryStore.CommandOutcome.UNCERTAIN else when (result) {
            is ClientOperationOutcome.Verified -> TransferObservationHistoryStore.CommandOutcome.VERIFIED
            is ClientOperationOutcome.Refused -> TransferObservationHistoryStore.CommandOutcome.REFUSED
            is ClientOperationOutcome.Pending -> TransferObservationHistoryStore.CommandOutcome.ACKNOWLEDGED
            is ClientOperationOutcome.Uncertain -> TransferObservationHistoryStore.CommandOutcome.UNCERTAIN
        }
        completed(outcome)
    }

    fun completed(result: LifecycleReply) = completed(when (result) {
        LifecycleReply.VERIFIED -> TransferObservationHistoryStore.CommandOutcome.VERIFIED
        LifecycleReply.REFUSED, LifecycleReply.NOT_FOUND -> TransferObservationHistoryStore.CommandOutcome.REFUSED
        LifecycleReply.ACKNOWLEDGED -> TransferObservationHistoryStore.CommandOutcome.ACKNOWLEDGED
        LifecycleReply.UNCERTAIN -> TransferObservationHistoryStore.CommandOutcome.UNCERTAIN
    })

    private fun completed(outcome: TransferObservationHistoryStore.CommandOutcome) {
        val requested = id ?: return
        try { store.recordCommandOutcome(scope, hash, requested, outcome, current) }
        catch (_: IllegalStateException) { }
        catch (_: org.json.JSONException) { }
        catch (_: SecurityException) { }
    }
}

@Composable
internal fun ProtocolCommandHistorySection(scope: String, hash: String, owner: DetailCopyOwner) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { TransferObservationHistoryStore(context) }
    val work = rememberCoroutineScope()
    val revision by TransferObservationHistoryStore.commandsRevision.collectAsState()
    val currentOwner by rememberUpdatedState(owner)
    val ownerId = owner.generation
    var open by remember(scope, hash, ownerId) { mutableStateOf(false) }
    var commandHistory by remember(scope, hash, ownerId) { mutableStateOf<TransferObservationHistoryStore.Commands?>(null) }
    var loaded by remember(scope, hash, ownerId) { mutableStateOf(false) }
    var busy by remember(scope, hash, ownerId) { mutableStateOf(false) }
    var notice by remember(scope, hash, ownerId) { mutableStateOf<String?>(null) }
    var pendingDelete by remember(scope, hash, ownerId) { mutableStateOf<Boolean?>(null) }

    fun allowed() = currentOwner.generation == ownerId && currentOwner.current()
    OutlinedButton(onClick = { open = !open }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (open) "Hide command history" else "Command history")
    }
    LaunchedEffect(scope, hash, ownerId, open, revision) {
        if (!open || !allowed()) return@LaunchedEffect
        try {
            val observed = withContext(Dispatchers.IO) { store.observe(scope, hash, null, emptyList())?.commands }
            if (allowed()) {
                commandHistory = observed
                loaded = true
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            loaded = false
            commandHistory = null
            notice = "Command history could not be read."
        }
    }
    if (!open || !allowed()) return
    val reviewed = commandHistory
    fun edit(enable: Boolean) {
        if (!loaded || busy || !allowed()) return
        busy = true
        pendingDelete = null
        notice = null
        work.launch {
            try {
                val saved = withContext(Dispatchers.IO) { store.editCommands(scope, hash, reviewed, enable, ::allowed) }
                if (allowed()) commandHistory = saved
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                notice = "Command history could not be changed."
            } finally {
                busy = false
            }
        }
    }
    if (loaded && reviewed == null) {
        Text("Save the commands you request for this transfer and any result Chunks can verify.")
        OutlinedButton(onClick = { edit(true) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Save future commands")
        }
    } else if (reviewed != null) {
        if (reviewed.receipts.isEmpty()) Text("No saved commands yet.")
        val lines = reviewed.receipts.asReversed().flatMap { receipt ->
            val result = when (receipt.outcome) {
                TransferObservationHistoryStore.CommandOutcome.VERIFIED -> "The client’s readback verified the requested result."
                TransferObservationHistoryStore.CommandOutcome.REFUSED -> "The client refused the command."
                TransferObservationHistoryStore.CommandOutcome.ACKNOWLEDGED -> "The client acknowledged the command. Its effect remains unverified."
                TransferObservationHistoryStore.CommandOutcome.UNCERTAIN -> "The result is unknown."
                null -> "The result is still unconfirmed."
            }
            listOf("${outcomeTime(receipt.requestedAt)} · Requested ${receipt.kind.label.lowercase(java.util.Locale.ROOT)}",
                receipt.settledAt?.let { "${outcomeTime(it)} · $result" } ?: result)
        }
        val safeCopy = DetailCopyOwner(ownerId to reviewed) {
            allowed() && open && !busy && pendingDelete == null && commandHistory == reviewed &&
                runCatching { store.confirmsCommandsReview(scope, hash, reviewed) }.getOrDefault(false)
        }
        if (lines.isNotEmpty()) {
            SelectableDetailText(safeCopy, lines) { lines.forEach { Text(it) } }
            CopyDetailValue(safeCopy, "Copy command history", lines.joinToString("\n"))
            OutlinedButton(onClick = { pendingDelete = true }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Clear saved commands…")
            }
        }
        OutlinedButton(onClick = { pendingDelete = false }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Stop saving commands…")
        }
        pendingDelete?.let { keepSaving ->
            Text(if (keepSaving) "Erase saved commands for this transfer and keep recording new commands?"
                else "Stop recording commands for this transfer and erase its saved command history?")
            LocalTransferConfirmationActions(confirmLabel = if (keepSaving) "Clear commands" else "Stop and clear commands",
                cancelLabel = "Cancel", enabled = !busy, onConfirm = { edit(keepSaving) }, onCancel = { pendingDelete = null })
        }
    }
    notice?.let { Text(it) }
}
