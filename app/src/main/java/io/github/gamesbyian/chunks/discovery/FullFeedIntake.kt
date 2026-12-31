package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.AddClientLabel
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.ClientHashes
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentMagnet
import io.github.gamesbyian.chunks.rpc.QBittorrentRegisteredView
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** One v2 or hybrid feed item with its complete topics: a magnet, or the exact .torrent file already checked against them. */
internal class FullFeedItem(val identity: TorrentIdentity, val magnet: String?, val document: ByteArray?) {
    init { require(identity.v2 != null && (magnet == null) != (document == null)) }
    /** What the journal and later reads call it. */
    val key get() = identity.storedIdentity()
    override fun toString() = "Full feed item (redacted)"

    companion object {
        /** A v2 or hybrid magnet the client can take exactly as the feed states it. */
        fun magnet(entry: FeedEntry): FullFeedItem? {
            val identity = entry.magnetIdentity ?: return null
            val uri = entry.magnet ?: return null
            if (entry.conflictingIdentity || "btmh:" !in identity) return null
            val topics = QBittorrentMagnet.parse(uri) ?: return null
            if (topics.v1 != entry.infoHash) return null
            return FullFeedItem(topics, uri, null)
        }

        /** The hybrid file behind a link whose feed stated its v1 hash. */
        fun document(result: io.github.gamesbyian.chunks.TorrentLinkResult, statedV1: String): FullFeedItem? {
            val bytes = (result as? io.github.gamesbyian.chunks.TorrentLinkResult.Fetched)?.bytes ?: return null
            return try {
                val definition = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity
                if (definition.v1 != statedV1) return null
                io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.checkedRemoteV2Document(bytes, definition)
                FullFeedItem(definition, null, bytes)
            } catch (_: Exception) { null }
        }
    }
}

/** What automatic intake needs of a client that keeps complete v2 and hybrid identities. */
internal interface FullIntakePort {
    /** Whether this client's version can take them. Throws when unsure. */
    suspend fun ready(): Boolean

    /** One stopped registration. [start] sends one separate Start once the registration was seen. */
    suspend fun add(item: FullFeedItem, folder: String?, start: Boolean, beforeAdd: () -> String?): ClientOperationOutcome
    suspend fun observe(identity: TorrentIdentity): FeedAutoIntake.ObservedJob?
    /** Null when this exact job is not listed now. */
    suspend fun label(identity: TorrentIdentity, profileId: String, label: String, eligible: () -> Boolean): Boolean
}

/** The stopped registration, Start and category that Add and Details use on qBittorrent, for one feed item. */
internal class QBittorrentFullIntake(private val client: QBittorrentClient) : FullIntakePort {
    override suspend fun ready() = client.session().version in QBittorrentClient.fullIdentityVersions

    override suspend fun add(item: FullFeedItem, folder: String?, start: Boolean, beforeAdd: () -> String?): ClientOperationOutcome {
        val key = item.key
        val identity = item.identity
        fun unsure() = ClientOperationOutcome.Refused(key, tr("common.could_not_verify_the_client_first",
            "Could not verify the client first"), ClientOperationOutcome.Why.UNAVAILABLE)
        val place = try {
            // Either half of a hybrid already here is the same torrent.
            val present = setOfNotNull(identity.v1, requireNotNull(identity.v2).take(40))
            if (client.torrents().any { it.hash.lowercase() in present || it.reportedBep52?.identity?.let { job ->
                    job.v2 == identity.v2 || job.v1 != null && job.v1 == identity.v1 } == true })
                return ClientOperationOutcome.Refused(key, tr("common.already_in_this_client", "Already in this client"),
                    ClientOperationOutcome.Why.ALREADY_PRESENT)
            folder ?: ClientHashes.requireDirectory(client.session().defaultDownloadDirectory ?: return unsure())
        } catch (cancel: CancellationException) { throw cancel
        } catch (_: IOException) { return unsure()
        } catch (_: IllegalArgumentException) { return unsure() }
        val boundary = currentCoroutineContext()[ClientOperationWriteBoundary]
        var stopped: String? = null
        val added = client.registerStoppedDefinition(item.magnet, item.document, identity, place, prepare = { true }) {
            stopped = beforeAdd()
            if (stopped != null) throw ClientRefusedException(tr("common.stopped_2", "Stopped"))
            boundary?.beforeWrite()
        }
        stopped?.let { return ClientOperationOutcome.Refused(key, it, ClientOperationOutcome.Why.UNAVAILABLE) }
        if (added !is ClientOperationOutcome.Verified || !start) return added.under(key)
        val registration = added.observed?.reportedBep52
            ?: return ClientOperationOutcome.Pending(key, null, tr("discovery.full_feed_intake.added_stopped_start_was_not_sent",
                "Added stopped; Start was not sent"))
        val document = if (item.document == null) null else try { QBittorrentClient.RunDocument.check(registration, item.document) } catch (_: Exception) { null }
            ?: return ClientOperationOutcome.Pending(key, added.observed, tr("discovery.full_feed_intake.added_stopped_start_was_not_sent",
                "Added stopped; Start was not sent"))
        return when (val started = withContext(boundary ?: ClientOperationWriteBoundary {}) {
            client.setReportedStarted(registration, start = true, metadataOnly = item.document == null, document = document)
        }) {
            is ClientOperationOutcome.Verified -> ClientOperationOutcome.Verified(key, started.observed)
            is ClientOperationOutcome.Refused ->
                ClientOperationOutcome.Pending(key, added.observed, tr("common.added_stopped_start_was_refused",
                    "Added stopped; Start was refused"))
            else -> ClientOperationOutcome.Pending(key, added.observed, tr("common.added_start_was_not_confirmed",
                "Added; Start was not confirmed"))
        }
    }

    override suspend fun observe(identity: TorrentIdentity) =
        client.fullJob(identity)?.let { FeedAutoIntake.ObservedJob(it.runState.started) }

    override suspend fun label(identity: TorrentIdentity, profileId: String, label: String, eligible: () -> Boolean): Boolean {
        val registration = client.reportedMagnet(identity)?.reportedBep52 ?: return false
        return AddClientLabel.set(QBittorrentRegisteredView(client, registration), profileId, registration.locator, label,
            tr("common.the_client", "The client"), eligible).set
    }
}
