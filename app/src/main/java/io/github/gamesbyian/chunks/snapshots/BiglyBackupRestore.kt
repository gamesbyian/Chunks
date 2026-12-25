package io.github.gamesbyian.chunks.snapshots

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.ReviewableAlertDialog
import io.github.gamesbyian.chunks.BiglyAccount
import io.github.gamesbyian.chunks.BiglyMonitorClient
import io.github.gamesbyian.chunks.ProtocolAliasScope
import io.github.gamesbyian.chunks.RemoteCredentialLock
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.rpc.BiglyBtAddPlan
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * O122: several definitions given to BiglyBT, each through an Add authority of its own. One authority sends one document and
 * then answers only for that registration, so an answer that was lost is never taken from another job.
 */
internal class BiglyBackupClient(private val rpc: BiglyBtRpc, private val authorized: () -> Boolean) : TorrentClient by BiglyMonitorClient(rpc) {
    private val adds = ConcurrentHashMap<String, BiglyBtRpc.AddClient>()

    private suspend fun authority() =
        rpc.AddClient(rpc.transfers().instance ?: throw IOException("BiglyBT did not identify this session"), authorized)

    override suspend fun session() = authority().session()
    override suspend fun torrent(hash: String) = (adds[hash] ?: authority()).torrent(hash)
    override suspend fun transferFolders(): List<String?> = authority().transferFolders()

    override suspend fun add(request: ClientAddRequest) {
        val client = authority()
        // This Add must name its folder.
        val named = if (request.directory != null) request else request.copy(directory = client.session().defaultDownloadDirectory)
        val source = named.source as? ClientAddSource.TorrentFile
        if (source == null || BiglyBtAddPlan.review(source, named.directory) == null) throw ClientRefusedException(
            "BiglyBT takes only public v1 definitions up to 1 MiB with ${BiglyBtRpc.MAX_FILES} files and plain names from here")
        if (adds.putIfAbsent(source.infoHash, client) != null) throw ClientRefusedException("Already sent. Compare the snapshot again")
        client.add(named)
    }
}

/** The BiglyBT connection closes when a document picker opens. The snapshot is chosen first, then the account is opened. */
@Composable
internal fun BiglySnapshotImport(owner: Any, enabled: Boolean, open: (BiglyAccount.Panel) -> Unit) {
    key(owner, RemoteCredentialLock.capture(), TransferPrivacyPolicyStore.revision) {
        val resolver = LocalContext.current.contentResolver
        val active by rememberUpdatedState(enabled)
        var awaiting by remember { mutableStateOf(false) }
        var uri by remember { mutableStateOf<android.net.Uri?>(null) }
        var archive by remember { mutableStateOf<SnapshotManifestV1.Verified?>(null) }
        var notice by remember { mutableStateOf("") }
        val touch = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
            if (awaiting) uri = it
            awaiting = false
        }
        uri?.let { chosen -> LaunchedEffect(chosen) {
            try {
                archive = withContext(Dispatchers.IO) { SnapshotDocumentReaderV1.inspect(resolver, chosen) }
                notice = "Snapshot ready. Connect to compare it with BiglyBT. Nothing is added before your review."
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                notice = "Could not verify this snapshot."
            } finally { uri = null }
        } }
        OutlinedButton(enabled = enabled && !awaiting && uri == null, modifier = touch, onClick = {
            archive = null
            notice = ""
            awaiting = true
            try { picker.launch(arrayOf("*/*")) } catch (_: Exception) {
                awaiting = false
                notice = "Could not open the document picker."
            }
        }) { Text(if (uri == null) "Restore from a snapshot" else "Checking the snapshot…") }
        if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        archive?.let { ready -> OutlinedButton(enabled = enabled, modifier = touch, onClick = {
            if (active && archive === ready) {
                archive = null
                notice = ""
                open(BiglyAccount.Panel.Restore(ready))
            }
        }) { Text("Connect and compare with BiglyBT") } }
    }
}

@Composable
internal fun BiglyBackupRestoreDialog(account: BiglyAccount, archive: SnapshotManifestV1.Verified, close: () -> Unit) {
    val ticket = remember(account) { RemoteCredentialLock.capture() }
    val current = { RemoteCredentialLock.current(ticket) }
    val operations = remember(account) { ClientOperations(BiglyBackupClient(BiglyBtRpc(account.credentials), current)) }
    ReviewableAlertDialog(onDismissRequest = close, title = { Text("Restore to BiglyBT") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Every transfer in BiglyBT must be stopped first. It takes public v1 .torrent definitions only, up to 1 MiB, with up to " +
                "${BiglyBtRpc.MAX_FILES} files and plain names. File choices are not restored.")
            ClientBackupRestore(account.id, account.label?.takeIf { it.isNotBlank() } ?: "BiglyBT", ProtocolAliasScope.of(account.id), operations,
                archive, current)
        }
    }, confirmButton = {
        OutlinedButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to inventory") }
    })
}
