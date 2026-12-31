package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientFinishInOrderPort
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.receiptHash
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

private class FullOrderAction(val lease: AutoCloseable, val ownerCurrent: () -> Boolean)

/** Finish in Order for one v2 or hybrid qBittorrent job; its policy is kept under the complete identity. */
@Composable
internal fun FullIdentityFinishInOrder(
    profileId: String, clientLabel: String, registration: QBittorrentReportedIdentity,
    createClient: () -> QBittorrentClient?, current: Boolean, onChanged: () -> Unit, ownerCurrent: () -> Boolean
) {
    val context = LocalContext.current.applicationContext
    val latest by rememberUpdatedState(ownerCurrent)
    val receipts = remember(context) {
        ProtocolOperationReceipts.install(context)
        ProtocolOperationReceipts.owner
    }
    val action = remember(profileId, registration) { AtomicReference<FullOrderAction?>() }
    var revision by remember(profileId, registration) { mutableStateOf(0) }
    var files by remember(profileId, registration) { mutableStateOf<List<ClientFile>?>(null) }
    LaunchedEffect(profileId, registration, current, revision) {
        if (!current) return@LaunchedEffect
        files = try {
            withContext(Dispatchers.IO) { createClient()?.reportedOrderFiles(registration) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null // Without a confirmed file list the control is not offered.
        }
    }
    ClientOrderWaiting(registration.receiptHash, FinishInOrderScopes.protocol(profileId))
    val shown = files?.takeIf { rows -> rows.size > 1 && rows.none { it.completedBytes == null } } ?: return
    ServerFinishInOrderPanel(
        hash = registration.receiptHash, scope = FinishInOrderScopes.protocol(profileId),
        asLocal = remember(shown) { shown.map(ClientFinishInOrderPort::asPlannerFile) }, stale = !current,
        intro = tr("common.on_the_current_file_gets_high_and",
            "On {clientLabel} the current file gets High and the rest stay Normal. It moves on while Chunks is open and connected to " +
            "this client.",
            clientLabel),
        isActive = { index -> shown.firstOrNull { it.index == index }?.priority == ClientFilePriority.HIGH },
        twoBands = true,
        step = { store ->
            val active = action.get()
            val client = createClient()
            if (active == null || client == null) null
            else withContext(RemoteWriteOwnerFence(active.ownerCurrent)) {
                stepReportedFinishInOrder(client, registration, store, active.ownerCurrent, profileId)
            }
        },
        onMutationStarted = start@{
            if (!current || !latest()) return@start false
            val lease = receipts.reservePolicy(profileId, registration.receiptHash,
                ProtocolOperationKind.FINISH_IN_ORDER) ?: return@start false
            val privacy = TransferPrivacyPolicyStore.revision
            val lifecycle = TransferPrivacyRuntime.lifecycleRevision
            val credentials = RemoteCredentialLock.capture()
            action.set(FullOrderAction(lease) {
                latest() && RemoteCredentialLock.current(credentials) &&
                    privacy == TransferPrivacyPolicyStore.revision &&
                    lifecycle == TransferPrivacyRuntime.lifecycleRevision
            })
            true
        },
        mutationCurrent = { action.get()?.ownerCurrent?.invoke() == true },
        onSettled = {
            action.getAndSet(null)?.lease?.close()
            revision++
            onChanged()
        })
}
