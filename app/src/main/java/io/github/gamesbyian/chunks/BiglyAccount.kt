package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.model.RemoteProtocolReadOnlyClient
import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.privacy.ProtocolTransferPrivacyGate
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

/** Receipt for an authenticated instance, deliberately distinct from a LIVE transfer snapshot. */
internal class BiglyAccount(
    val credentials: RemoteCredentials,
    val label: String?,
    val rememberTicket: Long? = null,
    val saved: RememberedRemoteProtocolProfiles.Profile? = null,
    val initialPanel: Panel = Panel.INVENTORY
) {
    sealed interface Panel {
        object INVENTORY : Panel
        object LIMITS : Panel
        object ORDER : Panel
        class Compare(val report: Map<String, Long>) : Panel
        class Restore(val snapshot: io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1.Verified) : Panel
    }

    val id = RemoteBackendIdentity.of(RemoteBackendKind.BIGLYBT, credentials.endpoint, credentials.username).value
    init {
        require(initialPanel == Panel.INVENTORY || saved != null)
        require(saved == null || (saved.backend == RemoteBackendKind.BIGLYBT && saved.credentials == credentials &&
            saved.id == id && saved.delugeDaemonHostId == null && rememberTicket == null))
    }

    class Read private constructor(val owner: BiglyAccount, val review: ClientInventoryReview, val at: Long) {
        companion object {
            suspend fun authenticate(account: BiglyAccount): Read {
                val result = inspectAdditionalClient(InspectableRemoteClient.BIGLYBT, account.credentials)
                return Read(account, result, System.currentTimeMillis())
            }
        }
    }
    override fun toString() = "BiglyBT connection (redacted)"
}

@Composable
internal fun BiglyAccountScreen(
    account: BiglyAccount,
    onVerified: suspend (BiglyAccount.Read) -> String,
    view: (CombinedReadOnlyProtocolProfile) -> Unit,
    close: () -> Unit
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, account) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) close() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val privacy = requireNotNull(CombinedReadOnlyProtocolAdmission.accountPrivacyScope(
        RemoteBackendKind.BIGLYBT, account.id))
    ProtocolTransferPrivacyGate(privacy, "BiglyBT", onBack = close) {
        var review by remember(account) { mutableStateOf<ClientInventoryReview?>(null) }
        var notice by remember(account) { mutableStateOf("Checking BiglyBT authentication and inventory…") }
        LaunchedEffect(account) {
            try {
                val read = BiglyAccount.Read.authenticate(account)
                notice = onVerified(read)
                review = read.review
            } catch (_: TimeoutCancellationException) {
                notice = "BiglyBT did not answer in time. Reconnect to try again."
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                notice = RemoteProtocolConnect.explain(failure)
            }
        }
        Column {
            Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            OutlinedButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Back to connections")
            }
        }
        review?.let {
            // Only enter the requested panel after this account's inventory was authenticated.
            var panel by remember(account) { mutableStateOf(account.initialPanel) }
            if (panel == BiglyAccount.Panel.ORDER) BiglyBtQueueReviewDialog(account) { panel = BiglyAccount.Panel.INVENTORY }
            else if (panel == BiglyAccount.Panel.LIMITS || panel is BiglyAccount.Panel.Compare)
                BiglyLimitDialog(account, notice, (panel as? BiglyAccount.Panel.Compare)?.report) { panel = BiglyAccount.Panel.INVENTORY }
            else if (panel is BiglyAccount.Panel.Restore) io.github.gamesbyian.chunks.snapshots.BiglyBackupRestoreDialog(account,
                (panel as BiglyAccount.Panel.Restore).snapshot) { panel = BiglyAccount.Panel.INVENTORY }
            else AdditionalClientInspectionDialog(load = ::inspectAdditionalClient, initial = it,
                openLimits = { panel = BiglyAccount.Panel.LIMITS }, openOrder = { panel = BiglyAccount.Panel.ORDER },
                openTransfers = { allowAdd ->
                    val ticket = RemoteCredentialLock.capture()
                    val config = RemoteProtocolReadOnlyClient.Configuration(RemoteBackendKind.BIGLYBT, account.credentials)
                    val verified = RemoteProtocolReadOnlyClient().inspect(config)
                    check(RemoteCredentialLock.current(ticket) && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
                    view(RemoteProtocolCombinedProfiles.transient(config, verified,
                        account.label?.takeIf { label -> label.isNotBlank() } ?: "BiglyBT", allowBiglyAdd = allowAdd))
                },
                connectedNotice = notice, close = close)
        }
    }
}
