package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.AddressedShare
import io.github.gamesbyian.chunks.model.TorrentIdentityHandoff
import io.github.gamesbyian.chunks.model.addressDisclosure
import io.github.gamesbyian.chunks.model.addressedMagnet
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.ClientSourceKind
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O162: a magnet with the addresses a client reports for one job, for clients that export no .torrent. Only a list that
 * can be reviewed whole is offered. A client that does not say whether the job is private is treated as if it is.
 */
internal class ReportedAddressShare private constructor(
    private val identity: String, private val addresses: TorrentMetainfoReader.ShareAddresses, override val isPrivate: Boolean
) : AddressedShare {
    override val filename: String? = null
    override val hasTrackers get() = addresses.trackers.isNotEmpty()
    override val disclosure = addressDisclosure(addresses)
    /** The reviewed list itself, compared again before anything leaves the app. */
    fun bytes() = (listOf(identity, isPrivate.toString()) + addresses.trackers + "" + addresses.seeds).joinToString("\n").toByteArray()
    override fun matches(bytes: ByteArray) = bytes().contentEquals(bytes)
    override fun sensitiveMagnet(fresh: ByteArray): String? = if (matches(fresh)) addressedMagnet(identity, addresses) else null

    companion object {
        /** Null when the client lists no address, or one that cannot be reviewed. */
        suspend fun read(client: TorrentClient, hash: String, name: String): ReportedAddressShare? {
            val identity = TorrentIdentityHandoff.prepare(hash, name) ?: return null
            suspend fun list(kind: ClientSourceKind): List<String>? =
                if (kind !in client.sourceKinds) emptyList() else client.sources(hash, kind)?.entries?.map { it.address }
            val trackers = list(ClientSourceKind.TRACKER) ?: return null
            val seeds = list(ClientSourceKind.WEB_SEED) ?: return null
            if (trackers.isEmpty() && seeds.isEmpty()) return null
            val private = client.privateTorrent(hash) != false
            return TorrentMetainfoReader.shareAddresses(trackers, seeds)?.let { ReportedAddressShare(identity, it, private) }
        }
    }
}

@Composable
internal fun ReportedAddressShareSection(
    hash: String, name: String, client: TorrentClient, clientLabel: String, enabled: Boolean,
    copyOwner: DetailCopyOwner?, tag: String,
    magnetAction: (android.content.Context, String, Boolean) -> Boolean = ::offerIdentityMagnet
) {
    if (copyOwner == null || TorrentIdentityHandoff.prepare(hash, name) == null) return
    var request by remember(hash, client) { mutableIntStateOf(0) }
    var share by remember(hash, client) { mutableStateOf<ReportedAddressShare?>(null) }
    var approved by remember(hash, client) { mutableStateOf<(() -> Boolean)?>(null) }
    var busy by remember(hash, client) { mutableStateOf(false) }
    var line by remember(hash, client) { mutableStateOf<String?>(null) }
    val requested = request
    LaunchedEffect(hash, client, requested) {
        if (requested == 0) return@LaunchedEffect
        busy = true
        share = null
        line = null
        try {
            share = withContext(Dispatchers.IO) { ReportedAddressShare.read(client, hash, name) }
            if (share == null) line = tr("reported_address_share.lists_no_trackers_or_web_seeds_that",
                "{clientLabel} lists no trackers or web seeds that Chunks can review here.",
                clientLabel)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            line = tr("reported_address_share.the_addresses_could_not_be_read",
                "The addresses could not be read: {failure}",
                RemoteProtocolConnect.explain(failure))
        } finally { busy = false }
    }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = {
            approved = shareApproval(copyOwner)
            request++
        }, enabled = enabled && !busy, modifier = button.testTag("$tag.review_addresses")) {
            Text(tr("reported_address_share.review_trackers_to_share", "Review trackers to share"))
        }
        val exact = share
        if (enabled && exact != null && approved?.invoke() == true) key(exact, copyOwner.generation) {
            SensitiveDefinitionShare(exact, tag, { ReportedAddressShare.read(client, hash, name)?.bytes() }, null, magnetAction,
                current = { share === exact && approved?.invoke() == true }, busy = { busy }, setBusy = { busy = it },
                report = { line = it })
        }
        line?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

/** Holds only while this visit, its privacy settings and its login all stay as they are now. */
private fun shareApproval(copyOwner: DetailCopyOwner): () -> Boolean {
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val policy = TransferPrivacyPolicyStore.revision
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val credential = RemoteCredentialLock.capture()
    return {
        copyOwner.current() && visibility == TransferPrivacyRuntime.visibilityRevision &&
            policy == TransferPrivacyPolicyStore.revision && lifecycle == TransferPrivacyRuntime.lifecycleRevision &&
            RemoteCredentialLock.current(credential)
    }
}
