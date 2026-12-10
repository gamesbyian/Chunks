package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.SmartRoutingAddSuggestion
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The short-lived proposal owns only classified facts and an exact target. */
internal class SmartRoutingMoveReview {
    class Proposal(val hash: String, val target: ProtocolMoveTarget, val kind: SmartRoutingPreview.Kind,
                   val confidence: Int, val stillAuthorized: () -> Boolean) {
        fun alreadySaved(policy: SmartRoutingPolicyStore.Policy) = policy.rules.any { rule ->
            rule.kind == kind && rule.minimumConfidence <= confidence && rule.targetEnvironmentId == target.id &&
                rule.conditions.isEmpty()
        }

        fun withRule(policy: SmartRoutingPolicyStore.Policy, id: String): SmartRoutingPolicyStore.Policy {
            val priority = policy.rules.minOfOrNull { it.priority } ?: 0
            val rule = SmartRoutingPreview.Rule(id, priority, kind, confidence, target.id)
            return policy.copy(rules = policy.rules + rule)
        }
    }

    var proposal by mutableStateOf<Proposal?>(null)
        private set
    var savedVersion by mutableIntStateOf(0)
        private set

    fun markSaved() { savedVersion++ }

    fun prepare(hash: String, target: ProtocolMoveTarget, title: String?, files: List<String>?): Proposal? {
        if (!hash.matches(V1_TRANSFER_HASH) || files.isNullOrEmpty() || files.size > 2000 ||
            files.any { path -> path.length > 4096 || path.any(Char::isISOControl) }) return null
        val evidence = SmartRoutingPreview.Evidence(title.orEmpty().take(2048).filterNot(Char::isISOControl), files)
        val classification = SmartRoutingPreview.classify(evidence)
        val kind = classification.kind ?: return null
        if (classification.ambiguous) return null
        val policy = TransferPrivacyPolicyStore.revision
        val visibility = TransferPrivacyRuntime.visibilityRevision
        val lifecycle = TransferPrivacyRuntime.lifecycleRevision
        val credentials = RemoteCredentialLock.capture()
        return Proposal(hash, target, kind, classification.confidence) {
            target.ownerCurrent() && policy == TransferPrivacyPolicyStore.revision &&
                visibility == TransferPrivacyRuntime.visibilityRevision && lifecycle == TransferPrivacyRuntime.lifecycleRevision &&
                RemoteCredentialLock.current(credentials)
        }
    }

    fun record(outcome: ClientOperationOutcome, candidate: Proposal?) {
        val reviewed = candidate ?: return
        if (outcome is ClientOperationOutcome.Verified && outcome.observed == null &&
            reviewed.hash == outcome.hash && reviewed.stillAuthorized()) proposal = reviewed
    }

    fun dismiss(expected: Proposal) {
        if (proposal === expected) proposal = null
    }
}

@Composable
internal fun SmartRoutingMoveReviewDialog(owner: SmartRoutingMoveReview) {
    val proposal = owner.proposal ?: return
    val context = LocalContext.current.applicationContext
    val store = remember(context) { SmartRoutingPolicyStore(context) }
    val scope = rememberCoroutineScope()
    var policy by remember(proposal) { mutableStateOf<SmartRoutingPolicyStore.Read?>(null) }
    var message by remember(proposal) { mutableStateOf<String?>(null) }
    var saving by remember(proposal) { mutableStateOf(false) }
    var saved by remember(proposal) { mutableStateOf(false) }
    val privacy = TransferPrivacyPolicyStore.revision
    val visible = TransferPrivacyRuntime.visibilityRevision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    if (!proposal.stillAuthorized()) {
        LaunchedEffect(proposal, privacy, visible, lifecycle) { owner.dismiss(proposal) }
        return
    }
    LaunchedEffect(proposal) { policy = withContext(Dispatchers.IO) { store.read() } }
    val reviewed = policy as? SmartRoutingPolicyStore.Read.Ready
    val sameRule = reviewed?.let { proposal.alreadySaved(it.policy) } == true
    val body = when {
        message != null -> message.orEmpty()
        policy == null -> "Reading saved routing rules…"
        reviewed == null -> "The existing routing rules could not be read."
        sameRule -> "A rule for this classification and destination already exists."
        else -> buildString {
            append("Suggest ${proposal.target.label} for ${SmartRoutingAddSuggestion.kindLabel(proposal.kind).lowercase()} ")
            append("classified with at least ${proposal.confidence}% confidence. Existing rules take precedence.")
            if (!reviewed.policy.enabled) append(" Enable Smart Routing in Options to use this rule.")
        }
    }
    AlertDialog(onDismissRequest = { if (!saving) owner.dismiss(proposal) },
        title = { Text("Remember this choice") }, text = { Text(body) },
        dismissButton = { TextButton(onClick = { owner.dismiss(proposal) }, enabled = !saving,
            modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (saved || sameRule) "Close" else "Cancel")
        } },
        confirmButton = {
            if (!saved && !sameRule) Button(enabled = reviewed != null && !saving,
                modifier = Modifier.heightIn(min = 48.dp), onClick = {
                val before = reviewed ?: return@Button
                if (saving || !proposal.stillAuthorized() || owner.proposal !== proposal) return@Button
                val id = "move-" + UUID.randomUUID().toString()
                val next = proposal.withRule(before.policy, id)
                saving = true
                scope.launch {
                    try {
                        val (result, confirmed) = withContext(Dispatchers.IO) {
                            val job = currentCoroutineContext()
                            val result = store.save(before.revision, next) {
                                job.isActive && owner.proposal === proposal && proposal.stillAuthorized()
                            }
                            val persisted = store.read()
                            result to (persisted is SmartRoutingPolicyStore.Read.Ready && persisted.revision == before.revision + 1 &&
                                persisted.policy == next)
                        }
                        saved = result == SmartRoutingPolicyStore.Save.SAVED && confirmed
                        if (saved) owner.markSaved()
                        message = when {
                            saved -> "Routing rule saved."
                            result == SmartRoutingPolicyStore.Save.STALE_REVISION -> "Rules changed. Reopen the review before saving."
                            else -> "The new routing rule could not be confirmed."
                        }
                        if (!saved) policy = SmartRoutingPolicyStore.Read.Unavailable
                    } finally { saving = false }
                }
            }) { Text("Save routing rule") }
        })
}
