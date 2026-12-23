package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalPeerAddress
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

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
        private val prefs = context.applicationContext.getSharedPreferences("chunks_timed_peer_bans_v1", Context.MODE_PRIVATE)

        /** Null when the saved list cannot be read: nothing is lifted until it is reset. */
        fun bansOrNull(): List<Ban>? = synchronized(LOCK) {
            try {
                val all = JSONArray(prefs.getString(K_BANS, "[]"))
                (0 until all.length()).map { i -> all.getJSONObject(i).let { o ->
                    Ban(o.getString("p"), o.getString("b"),
                        requireNotNull(o.getString("a").takeIf { LocalPeerAddress.canonical(it) == it }),
                        o.getLong("at"), o.getLong("next"), o.getBoolean("sent"))
                } }
            } catch (_: Exception) { null }
        }

        fun results(): List<Result> = synchronized(LOCK) {
            try {
                val all = JSONArray(prefs.getString(K_RESULTS, "[]"))
                (0 until all.length()).map { i -> all.getJSONObject(i).let { o ->
                    Result(o.getString("p"), o.getString("a"), o.getLong("t"), o.getString("x")) } }
            } catch (_: Exception) { emptyList() }
        }

        /** One end per client and address. */
        fun put(ban: Ban): Boolean = synchronized(LOCK) {
            val rest = bansOrNull()?.filterNot { it.profileId == ban.profileId && it.address == ban.address } ?: return@synchronized false
            rest.size < MAX && write(rest + ban, null)
        }

        fun replace(expected: Ban, next: Ban): Boolean = synchronized(LOCK) {
            val all = bansOrNull() ?: return@synchronized false
            expected in all && write(all.map { if (it == expected) next else it }, null)
        }

        fun finish(expected: Ban, at: Long, text: String): Boolean = synchronized(LOCK) {
            val all = bansOrNull() ?: return@synchronized false
            expected in all && write(all - expected, Result(expected.profileId, expected.address, at, text))
        }

        /** The person took over: this address keeps whatever the client says. */
        fun forget(profileId: String, address: String): Boolean = synchronized(LOCK) {
            val all = bansOrNull() ?: return@synchronized false
            val rest = all.filterNot { it.profileId == profileId && it.address == address }
            rest.size == all.size || write(rest, null)
        }

        fun reset(): Boolean = synchronized(LOCK) {
            try { prefs.edit().clear().commit() } catch (_: RuntimeException) { false }
        }

        private fun write(all: List<Ban>, result: Result?): Boolean = try {
            val edit = prefs.edit().putString(K_BANS, JSONArray().apply { all.forEach {
                put(JSONObject().put("p", it.profileId).put("b", it.binding).put("a", it.address)
                    .put("at", it.endsAtMillis).put("next", it.nextTryMillis).put("sent", it.sent))
            } }.toString())
            if (result != null) {
                val kept = (results().filterNot { it.profileId == result.profileId && it.address == result.address } + result)
                    .takeLast(MAX_RESULTS)
                edit.putString(K_RESULTS, JSONArray().apply { kept.forEach {
                    put(JSONObject().put("p", it.profileId).put("a", it.address).put("t", it.atMillis).put("x", it.text))
                } }.toString())
            }
            edit.commit()
        } catch (_: RuntimeException) { false }

        private companion object {
            val LOCK = Any()
            const val K_BANS = "bans"
            const val K_RESULTS = "results"
            const val MAX_RESULTS = 20
        }
    }

    /** One saved ban as a [TimedClientChange] of the shared pass. */
    class Change(private val store: Store, private val ban: Ban) : TimedClientChange {
        override val profileId get() = ban.profileId
        override val binding get() = ban.binding
        override val nextTryMillis get() = ban.nextTryMillis
        override fun later(now: Long) { store.replace(ban, ban.copy(nextTryMillis = now + TemporarySpeedMode.RETRY_MS)) }
        override fun gone(now: Long) {
            store.finish(ban, now, "This client changed or is no longer saved, so its ban was not lifted.")
        }
        override suspend fun settle(now: Long, owner: () -> Boolean, client: TorrentClient) = lift(store, ban, now, owner, client)
    }

    /** Bans now, and saves the end only once the client's own list shows a ban that was not there before. */
    suspend fun ban(context: Context, client: TorrentClient, target: TimedSwitchTarget, address: String, durationMillis: Long,
                    clientLabel: String, now: Long = System.currentTimeMillis()): String {
        require(durationMillis > 0)
        val before = RemotePeerBans.read(client) ?: return "The banned list could not be read from $clientLabel, so nothing was changed."
        if (address in before) return "$clientLabel already bans $address. That ban was left as it is, with no end."
        val result = RemotePeerBans.ban(client, address)
        val text = RemotePeerBans.describe(result, address, clientLabel, banning = true)
        if (result != RemotePeerBans.Result.Verified)
            return if (result is RemotePeerBans.Result.Refused) text else "$text No end was set."
        if (!Store(context).put(Ban(target.profileId, target.binding, address, now + durationMillis)))
            return "$text The end could not be saved, so it stays until you unban it."
        return if (TemporarySpeedMode.sync(context)) text else "$text It is lifted only while Chunks is open."
    }

    /** Reads the client's list first. An address someone already unbanned is left alone, and nothing is ever sent twice. */
    private suspend fun lift(store: Store, ban: Ban, now: Long, owner: () -> Boolean, client: TorrentClient) {
        val later = ban.copy(nextTryMillis = now + TemporarySpeedMode.RETRY_MS)
        if (!owner()) { store.replace(ban, later); return }
        val listed = RemotePeerBans.read(client)
        if (listed == null) { store.replace(ban, later); return }
        if (ban.address !in listed) {
            store.finish(ban, now, if (ban.sent) "The ban ended." else "It was already unbanned.")
            return
        }
        if (ban.sent) {
            store.finish(ban, now, "Chunks could not confirm the end of this ban. It is still banned.")
            return
        }
        val sent = later.copy(sent = true)
        var dispatched = false
        val result = try {
            withContext(RemoteWriteOwnerFence(owner)) {
                RemotePeerBans.unban(client, ban.address) {
                    // The last moment before the request, so a stop before it leaves nothing marked sent.
                    if (!owner() || !store.replace(ban, sent)) throw CancellationException("The end of the ban could not be recorded")
                    dispatched = true
                }
            }
        } catch (cancel: CancellationException) {
            if (!dispatched) store.replace(ban, later)
            throw cancel
        }
        val saved = if (dispatched) sent else ban
        when (result) {
            RemotePeerBans.Result.Verified -> store.finish(saved, now, "The ban ended.")
            is RemotePeerBans.Result.NotConfirmed -> store.finish(saved, now, result.reason)
            // A list that could not be read before the change sent nothing.
            is RemotePeerBans.Result.Refused -> if (dispatched) store.finish(saved, now, result.reason) else store.replace(ban, later)
            // The next read settles it.
            RemotePeerBans.Result.Uncertain -> Unit
        }
    }
}
