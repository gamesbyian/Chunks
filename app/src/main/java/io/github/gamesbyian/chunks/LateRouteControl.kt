package io.github.gamesbyian.chunks

import android.os.SystemClock
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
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
    val rule = LateRoute.singleRule(snapshot, target.id) ?: return
    val proposed = draft
    if (problem) Text("Automatic copy stopped. Check the rule, Local job and destination again.")
    if (proposed == null) {
        if (pending == true) OutlinedButton(onClick = {
            if (loading || !enabled || !owner()) return@OutlinedButton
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
                    draft = LateRoute(hash, registration, target.id, directory, snapshot) {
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
    Text("When metadata arrives, copy this job once to ${target.label} in ${proposed.directory} if the " +
        "saved ${SmartRoutingAddSuggestion.kindLabel(requireNotNull(rule.kind))} rule matches at 90% confidence or higher. " +
        "Only a stopped, public, single-file v1 job up to 64 MiB qualifies. The client receives the file name, " +
        "size and piece hashes without trackers. It may check existing files. No Start or payload copy. " +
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
