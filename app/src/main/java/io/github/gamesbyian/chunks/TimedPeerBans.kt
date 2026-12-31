package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalPeerAddress
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O075: a ban on a saved remote client that ends at a chosen time. The client itself keeps bans for good, so Chunks
 * remembers only the bans it made and confirmed, and lifts that exact address when its time is up. Runs with the timed
 * speed limits: same Android job, same saved-client and lock checks, one pass per client at a time.
 */
internal object TimedPeerBans {
    const val MAX = 200

    data class Ban(
        val profileId: String,
        /** The same server and account the ban was made on. */
        val binding: String,
        val address: String,
        val endsAtMillis: Long,
        val nextTryMillis: Long = endsAtMillis,
        /** The change was sent and not confirmed: only a read may settle it. */
        val sent: Boolean = false
    )

    data class Result(val profileId: String, val address: String, val atMillis: Long, val text: String)

    class Store(context: Context) {
        private val journal = JOURNAL.Store(
            context.applicationContext.getSharedPreferences("chunks_timed_peer_bans_v1", Context.MODE_PRIVATE)
        )

        /** Null when the saved list cannot be read: nothing is lifted until it is reset. */
        fun bansOrNull(): List<Ban>? = journal.entriesOrNull()

        fun results(): List<Result> = journal.results()

        /** One end per client and address. */
        fun put(ban: Ban): Boolean = journal.put(ban, MAX) { it.profileId == ban.profileId && it.address == ban.address }

        fun replace(expected: Ban, next: Ban): Boolean = journal.replace(expected, next)

        fun finish(expected: Ban, at: Long, text: String): Boolean =
            journal.finish(expected, Result(expected.profileId, expected.address, at, text))

        /** The person took over: this address keeps whatever the client says. */
        fun forget(profileId: String, address: String): Boolean =
            journal.forget { it.profileId == profileId && it.address == address }

        fun reset(): Boolean = journal.reset()

        private companion object {
            val JOURNAL = TimedChangeJournal(
                "bans",
                readEntry = { o -> Ban(o.getString("p"), o.getString("b"),
                    requireNotNull(o.getString("a").takeIf { LocalPeerAddress.canonical(it) == it }),
                    o.getLong("at"), o.getLong("next"), o.getBoolean("sent")) },
                writeEntry = { JSONObject().put("p", it.profileId).put("b", it.binding).put("a", it.address)
                    .put("at", it.endsAtMillis).put("next", it.nextTryMillis).put("sent", it.sent) },
                readResult = { Result(it.getString("p"), it.getString("a"), it.getLong("t"), it.getString("x")) },
                writeResult = { JSONObject().put("p", it.profileId).put("a", it.address).put("t", it.atMillis).put("x", it.text) },
                sameResultOwner = { a, b -> a.profileId == b.profileId && a.address == b.address }
            )
        }
    }

    /** One saved ban as a [TimedClientChange] of the shared pass. */
    class Change(private val store: Store, private val ban: Ban) : TimedClientChange {
        override val profileId get() = ban.profileId
        override val binding get() = ban.binding
        override fun later(now: Long) { store.replace(ban, ban.copy(nextTryMillis = now + TemporarySpeedMode.RETRY_MS)) }
        override fun gone(now: Long) {
            store.finish(ban, now, tr("timed_peer_bans.this_client_changed_or_is_no_longer",
                "This client changed or is no longer saved, so its ban was not lifted."))
        }
        override suspend fun settle(now: Long, owner: () -> Boolean, client: TorrentClient) = lift(store, ban, now, owner, client)
    }

    /** Bans now, and saves the end only once the client's own list shows a ban that was not there before. */
    suspend fun ban(context: Context, client: TorrentClient, target: TimedSwitchTarget, address: String, durationMillis: Long,
                    clientLabel: String, now: Long = System.currentTimeMillis()): String {
        require(durationMillis > 0)
        val before = RemotePeerBans.read(client) ?: return tr("timed_peer_bans.the_banned_list_could_not_be_read",
            "The banned list could not be read from {clientLabel}, so nothing was changed.",
            clientLabel)
        if (address in before) return tr("timed_peer_bans.already_bans_that_ban_was_left_as",
            "{clientLabel} already bans {address}. That ban was left as it is, with no end.",
            clientLabel, address)
        val result = RemotePeerBans.ban(client, address)
        val text = RemotePeerBans.describe(result, address, clientLabel, banning = true)
        if (result != RemotePeerBans.Result.Verified)
            return if (result is RemotePeerBans.Result.Refused) text else tr("timed_peer_bans.no_end_was_set",
                "{text} No end was set.",
                text)
        if (!Store(context).put(Ban(target.profileId, target.binding, address, now + durationMillis)))
            return tr("timed_peer_bans.the_end_could_not_be_saved_so",
                "{text} The end could not be saved, so it stays until you unban it.",
                text)
        return if (TemporarySpeedMode.sync(context)) text else tr("timed_peer_bans.it_is_lifted_only_while_chunks_is",
            "{text} It is lifted only while Chunks is open.",
            text)
    }

    /** Reads the client's list first. An address someone already unbanned is left alone, and nothing is ever sent twice. */
    private suspend fun lift(store: Store, ban: Ban, now: Long, owner: () -> Boolean, client: TorrentClient) {
        val later = ban.copy(nextTryMillis = now + TemporarySpeedMode.RETRY_MS)
        if (!owner()) { store.replace(ban, later); return }
        val listed = RemotePeerBans.read(client)
        if (listed == null) { store.replace(ban, later); return }
        if (ban.address !in listed) {
            store.finish(ban, now, if (ban.sent) tr("timed_peer_bans.the_ban_ended", "The ban ended.") else tr("timed_peer_bans.it_was_already_unbanned",
                "It was already unbanned."))
            return
        }
        if (ban.sent) {
            store.finish(ban, now, tr("timed_peer_bans.chunks_could_not_confirm_the_end_of",
                "Chunks could not confirm the end of this ban. It is still banned."))
            return
        }
        val sent = later.copy(sent = true)
        var dispatched = false
        val result = try {
            withContext(RemoteWriteOwnerFence(owner)) {
                RemotePeerBans.unban(client, ban.address) {
                    // The last moment before the request, so a stop before it leaves nothing marked sent.
                    if (!owner() || !store.replace(ban, sent)) throw CancellationException(tr("timed_peer_bans.the_end_of_the_ban_could_not",
                        "The end of the ban could not be recorded"))
                    dispatched = true
                }
            }
        } catch (cancel: CancellationException) {
            if (!dispatched) store.replace(ban, later)
            throw cancel
        }
        val saved = if (dispatched) sent else ban
        when (result) {
            RemotePeerBans.Result.Verified -> store.finish(saved, now, tr("timed_peer_bans.the_ban_ended", "The ban ended."))
            is RemotePeerBans.Result.NotConfirmed -> store.finish(saved, now, result.reason)
            // A list that could not be read before the change sent nothing.
            is RemotePeerBans.Result.Refused -> if (dispatched) store.finish(saved, now, result.reason) else store.replace(ban, later)
            // The next read settles it.
            RemotePeerBans.Result.Uncertain -> Unit
        }
    }
}
