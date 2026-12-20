package io.github.gamesbyian.chunks

import android.os.SystemClock
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.SmartRoutingConditionInput
import io.github.gamesbyian.chunks.model.SmartRoutingAddSuggestion
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.*
import kotlinx.coroutines.*

@Composable
internal fun LateRouteControl(hash: String, target: ProtocolMoveTarget, reviewed: LocalJobRegistration, pending: Boolean?, enabled: Boolean,
                              owner: () -> Boolean, send: (LateRoute) -> Unit) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val store = remember { SmartRoutingPolicyStore(app) }
    var policy by remember { mutableStateOf<SmartRoutingPolicyStore.Read.Ready?>(null) }
    var draft by remember { mutableStateOf<LateRoute?>(null) }
    var loading by remember { mutableStateOf(false) }
    var armed by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf(false) }
    val dispatch by rememberUpdatedState(send)
    LaunchedEffect(store) {
        policy = withContext(Dispatchers.IO) { store.read() as? SmartRoutingPolicyStore.Read.Ready }
    }
    val snapshot = policy ?: return
    val choices = remember(snapshot, target.id) { LateRoute.eligible(snapshot, target.id) }
    if (choices.isEmpty()) return
    var selected by remember(choices) { mutableIntStateOf(0) }
    val rule = choices[selected]
    var folder by remember(hash, reviewed, target.id, rule) { mutableStateOf(false) }
    val proposed = draft
    if (problem) Text("Automatic copy stopped. Check the rule, Local job and destination again.")
    if (proposed == null) {
        if (pending == true && choices.size > 1) {
            Text("Choose one rule to review. Earlier matching rules still take priority.")
            var open by remember { mutableStateOf(false) }
            androidx.compose.foundation.layout.Box {
                OutlinedButton({ open = true }, enabled = enabled && !loading) {
                    Text("Rule ${snapshot.policy.rules.indexOf(rule) + 1} · ${SmartRoutingAddSuggestion.kindLabel(requireNotNull(rule.kind))}")
                }
                androidx.compose.material3.DropdownMenu(open, { open = false }) {
                    choices.forEachIndexed { index, choice ->
                        androidx.compose.material3.DropdownMenuItem(text = {
                            Text("Rule ${snapshot.policy.rules.indexOf(choice) + 1} · ${SmartRoutingAddSuggestion.kindLabel(requireNotNull(choice.kind))}")
                        }, onClick = { if (!loading && draft == null) selected = index; open = false })
                    }
                }
            }
        }
        if (pending == true) androidx.compose.material3.FilterChip(
            selected = folder, onClick = { folder = !folder }, enabled = enabled && !loading,
            label = { Text(if (folder) "Folder · 2–32 files, up to one subfolder level" else "Choose a folder instead of one file") })
        if (pending == true) OutlinedButton(onClick = {
            if (loading || !enabled || !owner() || draft != null || choices[selected] != rule) return@OutlinedButton
            loading = true
            problem = false
            scope.launch {
                try {
                    val engine = LocalEngineHolder.current() ?: return@launch
                    val visibility = TransferPrivacyRuntime.visibilityRevision
                    val status = withContext(Dispatchers.IO) { engine.status(hash) } ?: return@launch
                    if (reviewed.token != status.nativeReviewToken || reviewed.place != status.savePath ||
                        status.metadataKnown || status.nativeReviewToken.isBlank() || status.savePath.isBlank() ||
                        status.infoHash != hash || !owner()) return@launch
                    val session = readRoutingTarget { target.createOperations().session(refresh = true) }
                        ?: return@launch
                    val directory = session.defaultDownloadDirectory ?: return@launch
                    val candidate = SmartRoutingAddSuggestion.candidateFor(target.id, target.label, session, false, false)
                    if (!candidate.placeKnown || !candidate.acceptsAdd || ClientCapability.ADD_TO_DIRECTORY !in session.capabilities ||
                        !owner() || visibility != TransferPrivacyRuntime.visibilityRevision) return@launch
                    val expires = SystemClock.elapsedRealtime() + 120_000
                    val registration = LocalJobRegistration(status.nativeReviewToken, status.savePath)
                    if (choices[selected] != rule) return@launch
                    draft = LateRoute(hash, registration, target.id, directory, snapshot, rule.id, folder = folder, prepareLookup = {
                        withContext(Dispatchers.IO) {
                            owner() && visibility == TransferPrivacyRuntime.visibilityRevision &&
                                io.github.gamesbyian.chunks.media.ChunksMedia.get(app).controller.prepareLateCopy(hash, target.id)
                        }
                    }) {
                        owner() && visibility == TransferPrivacyRuntime.visibilityRevision &&
                            SystemClock.elapsedRealtime() < expires && LocalEngineHolder.current() === engine &&
                            store.read() == snapshot
                    }
                } finally {
                    loading = false
                    problem = draft == null
                }
            }
        }, enabled = enabled && !loading, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Review automatic job copy after metadata…")
        }
        return
    }
    LaunchedEffect(proposed, armed, pending, enabled) {
        while (proposed.current() && enabled && pending != null) {
            if (pending == false) {
                if (armed && draft === proposed) {
                    draft = null
                    armed = false
                    dispatch(proposed)
                    return@LaunchedEffect
                }
                break
            }
            delay(1000)
        }
        problem = true
        draft = null
        armed = false
    }
    Text("Rule ${snapshot.policy.rules.indexOf(rule) + 1} must match first. No fallback will run.")
    for (condition in rule.conditions) {
        SmartRoutingConditionInput.from(condition)?.let { (type, value) -> Text("${type.label} · $value") }
    }
    Text("When metadata arrives, copy this job once to ${target.label} in ${proposed.directory} if the " +
        "saved ${SmartRoutingAddSuggestion.kindLabel(requireNotNull(rule.kind))} rule matches at ${maxOf(90, rule.minimumConfidence)}% classification confidence or higher. " +
        (if (proposed.folder) "Only a folder of 2–32 wanted files with at most one subfolder level qualifies. Every file must match that category. " +
            "The client receives the folder name, all relative file paths and sizes, and piece hashes. Priorities are not copied. "
        else "Only a single file qualifies. The client receives its name, size and piece hashes. ") +
        "Only stopped public v1 jobs up to 64 MiB. Trackers are omitted. The client may check existing files. No Start or payload copy. " +
        "A Local automatic artwork and metadata opt-out will also apply at the destination, even if Add is unconfirmed. " +
        "The Local job stays until you separately confirm removal. Keep this view open. Review expires in two minutes.")
    if (!armed) OutlinedButton(onClick = {
        if (loading || !enabled || draft !== proposed || !proposed.current() || pending != true)
            return@OutlinedButton
        loading = true
        scope.launch {
            try {
                val row = withContext(Dispatchers.IO) { LocalEngineHolder.current()?.status(hash) }
                if (draft === proposed && proposed.current() && row != null && row.infoHash == hash &&
                    !row.metadataKnown && row.nativeReviewToken == reviewed.token && row.savePath == reviewed.place) {
                    armed = true
                } else { draft = null; problem = true }
            } finally { loading = false }
        }
    }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Allow one stopped copy to ${target.label}") }
    else Text("Waiting for metadata on this device…")
    OutlinedButton(onClick = { draft = null; armed = false }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text("Cancel automatic copy")
    }
}
