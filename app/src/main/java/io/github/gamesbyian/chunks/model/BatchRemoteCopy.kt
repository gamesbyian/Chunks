package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.RemoteAddOutcome
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.util.Locale
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Batch **Copy Transfer to server**: add each selected local transfer's exact
 * torrent definition to the signed-in rTorrent account as a new, stopped job
 * at the server's default Place. Job-only (docs/CROSS-ENGINE-TRANSFER-JOBS.md):
 * no payload is sent, and the local device transfers are never changed.
 *
 * Items run one at a time. A transfer whose definition cannot be exported
 * with a matching identity is skipped (nothing was sent). The batch stops at
 * the first Add whose outcome is not confirmed, because that load may have
 * landed: it must be reconciled from a fresh server list, never repeated.
 */
internal object BatchRemoteCopy {
    const val MAX_ITEMS = 100

    data class Item(val infoHash: String, val name: String)

    enum class Result(private val labelMessage: Message) {
        ADDED(message("model.batch_remote_copy.added_stopped_on_the_remote_client", "added stopped on the remote client")),
        ALREADY_ON_REMOTE_CLIENT(message("model.batch_remote_copy.already_on_the_remote_client_not_added",
            "already on the remote client (not added again)")),
        NO_DEFINITION(message("model.batch_remote_copy.skipped_no_exact_torrent_definition_on_the",
            "skipped: no exact torrent definition on the local device")),
        NEEDS_TRACKER(message("model.batch_remote_copy.not_added_it_has_no_trackers_and",
            "not added: it has no trackers and rTorrent has DHT turned off")),
        TOO_LARGE(message("model.batch_remote_copy.not_added_its_torrent_file_is_larger",
            "not added: its .torrent file is larger than rTorrent accepts in one request")),
        UNCONFIRMED(message("model.batch_remote_copy.sent_but_not_confirmed_check_the_remote",
            "sent, but not confirmed — check the remote list; not retried")),
        NOT_RUN(message("common.not_attempted_the_batch_stopped_earlier", "not attempted (the batch stopped earlier)"));
        val label: String get() = labelMessage.text
    }

    /** Add/duplicate outcomes alone do not confer Move source-retirement
     * authority. A separate read-only, exact-account destination observation
     * must prove the job is registered before creating a verified Move journal
     * or carrying its presentation preferences. */
    fun observedDestinationForMove(result: Result, seen: TransferMove.Observation): Boolean =
        (result == Result.ADDED || result == Result.ALREADY_ON_REMOTE_CLIENT) &&
            seen == TransferMove.Observation.Present

    data class Report(val results: List<Pair<Item, Result>>) {
        val stoppedEarly: Boolean get() = results.any { it.second == Result.NOT_RUN }
        fun count(result: Result) = results.count { it.second == result }
        fun summary(): String = buildString {
            append(tr("model.batch_remote_copy.added_already_there",
                "{added} added, {alreadyONREMOTECLIENT} already there",
                count(Result.ADDED), count(Result.ALREADY_ON_REMOTE_CLIENT)))
            count(Result.NO_DEFINITION).takeIf { it > 0 }?.let { append(tr("model.batch_remote_copy.skipped", ", {value} skipped", it)) }
            count(Result.NEEDS_TRACKER).takeIf { it > 0 }?.let { append(tr("model.batch_remote_copy.not_added_no_trackers",
                ", {value} not added: no trackers",
                it)) }
            count(Result.TOO_LARGE).takeIf { it > 0 }?.let { append(tr("model.batch_remote_copy.not_added_torrent_file_too_large",
                ", {value} not added: .torrent file too large",
                it)) }
            count(Result.UNCONFIRMED).takeIf { it > 0 }?.let { append(tr("model.batch_remote_copy.unconfirmed", ", {value} unconfirmed", it)) }
            count(Result.NOT_RUN).takeIf { it > 0 }?.let { append(tr("model.batch_remote_copy.not_attempted", ", {value} not attempted", it)) }
            append(tr("model.batch_remote_copy.local_transfers_and_their_files_were_not",
                ". Local transfers and their files were not changed; the remote jobs start "))
            append(tr("model.batch_remote_copy.stopped_and_download_on_their_own", "stopped and download on their own."))
        }
    }

    fun validate(items: List<Item>): String? = when {
        items.isEmpty() -> tr("common.select_at_least_one_transfer", "Select at least one transfer.")
        items.size > MAX_ITEMS -> tr("common.copy_at_most_transfers_at_a_time", "Copy at most {maxITEMS} transfers at a time.", MAX_ITEMS)
        items.any { !Regex("[0-9a-fA-F]{40}").matches(it.infoHash) } ->
            tr("model.batch_remote_copy.only_transfers_with_a_v1_identity_can",
                "Only transfers with a v1 identity can be copied to rTorrent.")
        items.map { it.infoHash.lowercase(Locale.ROOT) }.toSet().size != items.size ->
            tr("common.the_selection_contains_a_duplicate_transfer", "The selection contains a duplicate transfer.")
        else -> null
    }

    suspend fun run(
        items: List<Item>,
        /** The local's exact original .torrent, or null. Read-only. */
        exportTorrent: suspend (String) -> ByteArray?,
        /** One stopped Add at the server default; returns its verified outcome. */
        addStopped: suspend (ByteArray) -> RemoteAddOutcome
    ): Report {
        require(validate(items) == null) { validate(items)!! }
        val results = ArrayList<Pair<Item, Result>>(items.size)
        var stopped = false
        for (item in items) {
            if (stopped) { results += item to Result.NOT_RUN; continue }
            val bytes = try { exportTorrent(item.infoHash) } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) { null }?.takeIf { definition ->
                try {
                    TorrentMetainfoReader.preview(definition).infoHashV1
                        .equals(item.infoHash, ignoreCase = true)
                } catch (_: Exception) { false }
            }
            if (bytes == null) { results += item to Result.NO_DEFINITION; continue }
            val outcome = try { addStopped(bytes) } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: io.github.gamesbyian.chunks.rpc.RTorrentNeedsTrackerException) {
                results += item to Result.NEEDS_TRACKER; continue
            } catch (_: io.github.gamesbyian.chunks.rpc.RTorrentRequestTooLargeException) {
                results += item to Result.TOO_LARGE; continue
            } catch (_: Exception) { null }
            results += item to when (outcome) {
                is RemoteAddOutcome.VerifiedStopped -> Result.ADDED
                is RemoteAddOutcome.AlreadyPresent -> Result.ALREADY_ON_REMOTE_CLIENT
                else -> { stopped = true; Result.UNCONFIRMED }
            }
        }
        return Report(results)
    }
}
