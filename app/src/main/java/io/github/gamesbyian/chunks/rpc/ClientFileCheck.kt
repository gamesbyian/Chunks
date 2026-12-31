package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O102: follows a client's own piece check to its end with exact reads. The client hashes the files in the folder it
 * reports, so a finished check says which bytes are really there, also right after it moved them. It never writes.
 * Reads must be further apart than a client refreshes what it reports: 1.5 seconds on qBittorrent.
 */
internal object ClientFileCheck {
    sealed interface Result {
        /** The check was seen running and then ended. [row] is what the client found. */
        data class Finished(val row: ClientTorrent) : Result
        /** The client answered, but never showed a running check. That proves nothing about the files. */
        data class NotSeen(val row: ClientTorrent) : Result
        data object Gone : Result
        /** Still running at the limit, or the client stopped answering. */
        data object Unfinished : Result
    }

    suspend fun follow(client: TorrentClient, hash: String, current: () -> Boolean = { true }, pollMillis: Long = 2_000,
                       limitMillis: Long = 6L * 60 * 60_000, checking: (ClientTorrent) -> Unit = {}): Result =
        withTimeoutOrNull<Result>(limitMillis) {
            followCurrent(client, hash, current, pollMillis, checking)
        } ?: Result.Unfinished

    private suspend fun followCurrent(client: TorrentClient, hash: String, current: () -> Boolean, pollMillis: Long,
                                      checking: (ClientTorrent) -> Unit): Result {
        var seen = false
        var settled = 0
        var lost = 0
        var least: Long? = null
        var last: Long? = null
        while (current()) {
            val row = try { client.torrent(hash).also { lost = 0 } }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) {
                    if (++lost >= LOST) return Result.Unfinished
                    delay(pollMillis)
                    continue
                }
            currentCoroutineContext().ensureActive()
            if (!current()) return Result.Unfinished
            // qBittorrent can list a stopped transfer at 0% and then whole without ever saying that it checks. Only a
            // check brings bytes back to a transfer that is not downloading.
            row?.completedBytes?.takeIf { row.runState != ClientRunState.DOWNLOADING }?.let { done ->
                if (least?.let { done > it } == true) seen = true
                least = minOf(least ?: done, done)
            }
            // Without a download, a count that still moves is a check still at work, whatever state the client names.
            if (row != null && row.runState != ClientRunState.DOWNLOADING && row.completedBytes != last) settled = 0
            last = row?.completedBytes
            when {
                row == null -> return Result.Gone
                row.runState == ClientRunState.CHECKING -> { seen = true; settled = 0; checking(row) }
                row.runState == ClientRunState.MOVING -> settled = 0
                // One more read, because a client can report another state between two pieces of work.
                ++settled >= if (seen) 2 else UNSTARTED -> return if (seen) Result.Finished(row) else Result.NotSeen(row)
            }
            delay(pollMillis)
        }
        return Result.Unfinished
    }

    fun text(result: Result, clientLabel: String): String = when (result) {
        is Result.Finished -> {
            val folder = result.row.downloadDirectory?.let { " in $it" }.orEmpty()
            val total = result.row.totalBytes; val found = result.row.completedBytes
            when {
                result.row.runState == ClientRunState.ERROR -> tr("rpc.client_file_check.finished_the_check_with_an_error_its",
                    "{clientLabel} finished the check with an error. Its files{folder} may be missing.",
                    clientLabel, folder)
                total == null || found == null -> tr("rpc.client_file_check.finished_the_check_but_did_not_say",
                    "{clientLabel} finished the check{folder} but did not say how much it found.",
                    clientLabel, folder)
                found >= total -> tr("rpc.client_file_check.checked_every_piece_all_files_are_complete",
                    "{clientLabel} checked every piece{folder}: all files are complete there.",
                    clientLabel, folder)
                else -> tr("rpc.client_file_check.checked_every_piece_is_there_and_correct",
                    "{clientLabel} checked every piece{folder}: {found}% is there and correct. The rest is missing, damaged or not " +
                    "downloaded.",
                    clientLabel, folder, found * 100 / maxOf(total, 1))
            }
        }
        is Result.NotSeen -> tr("rpc.client_file_check.accepted_the_request_but_did_not_show",
            "{clientLabel} accepted the request but did not show a check running, so the files are not confirmed. A small transfer " +
            "can finish too quickly to see.",
            clientLabel)
        Result.Gone -> tr("rpc.client_file_check.the_transfer_is_no_longer_on", "The transfer is no longer on {clientLabel}.", clientLabel)
        Result.Unfinished -> tr("rpc.client_file_check.the_check_has_not_finished_yet_refresh",
            "The check has not finished yet. Refresh to see its result.")
    }

    private const val LOST = 5
    private const val UNSTARTED = 5
}
