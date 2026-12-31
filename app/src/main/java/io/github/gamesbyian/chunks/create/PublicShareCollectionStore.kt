package io.github.gamesbyian.chunks.create

import android.content.Context
import java.util.Collections
import java.util.UUID
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O109: the only device-local owner of explicitly saved public share entries.
 * One private versioned record; no engine, network, source URI, tracker, import,
 * automatic publication, or transfer scan. App backup is disabled.
 * A failed SharedPreferences commit can change its process cache, so fence the
 * whole collection until a fresh process can inspect what actually persisted.
 */
internal class PublicShareCollectionStore internal constructor(
    private val storage: Storage,
    private val authority: Authority
) {
    constructor(context: Context) : this(PreferenceStorage(context.applicationContext), processAuthority)

    internal interface Storage {
        fun read(): String?
        fun commit(value: String): Boolean
    }

    internal class Authority {
        val lock = Any()
        @Volatile var token: Any? = Any()
    }

    internal class Snapshot internal constructor(
        internal val raw: String?, internal val token: Any,
        entries: List<PublicShareManifest>
    ) {
        val entries: List<PublicShareManifest> = Collections.unmodifiableList(entries)
    }

    enum class Result {
        VERIFIED, CONFLICT, DUPLICATE, FULL, REFUSED, UNAVAILABLE, UNVERIFIED
    }

    fun observe(): Snapshot? = synchronized(authority.lock) {
        val token = authority.token ?: return@synchronized null
        try {
            val raw = storage.read()
            Snapshot(raw, token, decode(raw))
        } catch (_: Exception) {
            authority.token = Any()
            null
        }
    }

    /** Main-thread handoff check: no disk access and no acquisition of the write lock. */
    fun current(snapshot: Snapshot): Boolean = authority.token === snapshot.token

    fun addNew(expected: Snapshot, entry: PublicShareManifest, authorized: () -> Boolean): Result =
        change(expected, authorized) { before ->
            when {
                before.any { it.shareId == entry.shareId } -> Edit.Refused(Result.DUPLICATE)
                before.size >= PublicShareManifest.MAX_ENTRIES -> Edit.Refused(Result.FULL)
                else -> Edit.Changed(before + entry)
            }
        }

    fun revise(expected: Snapshot, id: String, revised: PublicShareManifest, authorized: () -> Boolean): Result =
        change(expected, authorized) { before ->
            val old = before.singleOrNull { it.shareId == id }
            if (old == null || old.shareId != revised.shareId || old.magnet != revised.magnet)
                Edit.Refused(Result.REFUSED)
            else Edit.Changed(before.map { if (it.shareId == id) revised else it })
        }

    fun remove(expected: Snapshot, id: String, authorized: () -> Boolean): Result =
        change(expected, authorized) { before ->
            if (before.none { it.shareId == id }) Edit.Refused(Result.REFUSED)
            else Edit.Changed(before.filterNot { it.shareId == id })
        }

    /** Reopen the exact saved revision without regenerating an already staged collection. */
    fun reviewStillCurrent(expected: Snapshot): Boolean = synchronized(authority.lock) { fresh(expected) != null }

    /** Reopen the exact saved revision before creating export bytes. */
    fun reviewedBytes(expected: Snapshot, selected: Set<String>,
                      format: PublicShareExportFormat = PublicShareExportFormat.JSON): ByteArray? =
        synchronized(authority.lock) {
            if (selected.isEmpty() || selected.size > PublicShareManifest.MAX_ENTRIES)
                return@synchronized null
            val fresh = fresh(expected) ?: return@synchronized null
            val entries = fresh.filter { it.shareId in selected }
            if (entries.size != selected.size) return@synchronized null
            PublicShareManifest.collectionBytes(entries, format)
        }

    private sealed class Edit {
        class Changed(val entries: List<PublicShareManifest>) : Edit()
        class Refused(val result: Result) : Edit()
    }

    /** Reopen the stored revision under the common lock. Identical bytes retain their already validated entries. */
    private fun fresh(expected: Snapshot): List<PublicShareManifest>? {
        if (!current(expected)) return null
        return try {
            val raw = storage.read()
            if (raw != expected.raw) {
                authority.token = Any()
                null
            } else expected.entries
        } catch (_: Exception) {
            authority.token = Any()
            null
        }
    }

    private fun change(expected: Snapshot, authorized: () -> Boolean,
                       edit: (List<PublicShareManifest>) -> Edit): Result = synchronized(authority.lock) {
        if (authority.token == null) return@synchronized Result.UNVERIFIED
        val before = fresh(expected) ?: return@synchronized Result.CONFLICT
        when (val change = edit(before)) {
            is Edit.Refused -> change.result
            is Edit.Changed -> {
                val value = try {
                    JSONObject().put("schema", 1).put("revision", UUID.randomUUID().toString())
                        .put("manifest", PublicShareManifest.collectionJson(change.entries)).toString()
                        .also { require(it.length <= MAX_RECORD) }
                } catch (_: Exception) {
                    return@synchronized Result.UNAVAILABLE
                }
                if (!authorized()) return@synchronized Result.REFUSED
                // Invalidate every previously issued export ticket before attempting a write.
                // A failed or thrown commit must not expose an unverified in-memory value.
                authority.token = null
                val verified = try { storage.commit(value) && storage.read() == value }
                    catch (_: Exception) { false }
                if (!verified) Result.UNVERIFIED
                else {
                    authority.token = Any()
                    Result.VERIFIED
                }
            }
        }
    }

    private fun decode(raw: String?): List<PublicShareManifest> {
        if (raw == null) return emptyList()
        check(raw.length <= MAX_RECORD)
        val json = JSONObject(raw)
        check(json.keys().asSequence().toSet() == setOf("schema", "revision", "manifest"))
        check(json.opt("schema") == 1)
        val revision = json.opt("revision") as? String ?: error(tr("create.public_share_collection_store.invalid_collection_revision",
            "Invalid collection revision"))
        check(UUID.fromString(revision).toString() == revision)
        return PublicShareManifest.decodeStoredCollection(
            json.opt("manifest") as? JSONObject ?: error(tr("create.public_share_collection_store.invalid_public_collection",
                "Invalid public collection"))
        )
    }

    private class PreferenceStorage(private val context: Context) : Storage {
        private val prefs by lazy {
            context.getSharedPreferences("chunks_public_share_collection_v1", Context.MODE_PRIVATE)
        }
        override fun read(): String? = prefs.getString("collection", null)
        override fun commit(value: String): Boolean = prefs.edit().putString("collection", value).commit()
    }

    companion object {
        private const val MAX_RECORD = 512 * 1024
        private val processAuthority = Authority()
    }
}

internal fun publicShareSaveMessage(result: PublicShareCollectionStore.Result): String = when (result) {
    PublicShareCollectionStore.Result.VERIFIED -> tr("create.public_share_collection_store.saved_on_this_device_nothing_was_published",
        "Saved on this device. Nothing was published.")
    PublicShareCollectionStore.Result.CONFLICT -> tr("common.the_saved_collection_changed_reload_and_review",
        "The saved collection changed. Reload and review again.")
    PublicShareCollectionStore.Result.DUPLICATE -> tr("create.public_share_collection_store.this_torrent_already_has_a_saved_entry",
        "This torrent already has a saved entry. Review its revision in saved public shares.")
    PublicShareCollectionStore.Result.FULL -> tr("create.public_share_collection_store.the_saved_collection_is_full_32_entries",
        "The saved collection is full (32 entries). Review and remove an entry first.")
    PublicShareCollectionStore.Result.REFUSED -> tr("create.public_share_collection_store.the_review_is_no_longer_current_nothing",
        "The review is no longer current. Nothing was authorized.")
    PublicShareCollectionStore.Result.UNAVAILABLE -> tr("create.public_share_collection_store.the_saved_collection_could_not_be_verified",
        "The saved collection could not be verified. Reload or restart Chunks before further changes.")
    PublicShareCollectionStore.Result.UNVERIFIED ->
        tr("create.public_share_collection_store.the_saved_change_could_not_be_verified",
            "The saved change could not be verified. Restart Chunks to inspect persisted entries. No automatic retry or export.")
}
