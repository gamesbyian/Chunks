package io.github.gamesbyian.chunks

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun LocalVerifiedQueueOrder(
    selected: UnifiedTransferKey, token: String, engine: LocalTorrentEngine,
    observation: UnifiedTransferObservation?, detail: DetailCopyOwner?, current: Boolean
) = key(engine, selected, token, TransferPrivacyPolicyStore.revision, TransferPrivacyRuntime.lifecycleRevision) {
    VerifiedQueueActions(selected, token, engine, observation, detail, current)
}

@Composable
private fun VerifiedQueueActions(
    selected: UnifiedTransferKey, token: String, engine: LocalTorrentEngine,
    observation: UnifiedTransferObservation?, detail: DetailCopyOwner?, current: Boolean
) {
    // Keep the command alive while the mutation fence temporarily invalidates inventory.
    val context = LocalContext.current.applicationContext
    val client = remember(context) { LocalTorrentClient.forApp(context) }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    if (!current || detail == null || !detail.current() || observation?.key != selected ||
        observation.localRegistration != token || observation.localIdentityUnresolved) return
    notice?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    if (observation.started != false) return
    val place = observation.reportedSaveFolder?.takeIf { it.startsWith("/") } ?: return
    val local = LocalFolderOwner(selected.identity, token, place)
    val owner = ProtocolOperationReceipts.owner
    val receiptKey = ProtocolOperationReceiptOwner.Key(selected.environment.value, selected.storedIdentity())
    val enabled = !busy && !LocalMutationFence.revision.blockingState.value && !owner.blocksWrite(receiptKey)
    val policy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val allowed = {
        detail.current() && LocalEngineHolder.current() === engine &&
            policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision
    }
    ReviewedQueueOrderActions(client, selected.identity.legacyLocator(), token, enabled, allowed,
        mayCopy = { !LocalMutationFence.revision.blocksMutations() }, local = local) { reviewed, target ->
        if (enabled && !busy && allowed()) {
            busy = true
            notice = null
            scope.launch {
                try {
                    notice = when (client.moveVerifiedQueue(local, reviewed, target, owner, allowed)) {
                        is ClientOperationOutcome.Verified -> "Verified the new download order for this session."
                        is ClientOperationOutcome.Refused -> "Queue move refused. Review the current order again."
                        else -> "Queue move unconfirmed. Check the current order before another move."
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    notice = "Could not verify the queue move. Check the current order."
                } finally {
                    busy = false
                }
            }
        }
    }
}
