package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.LocalEngineHolder
import io.github.gamesbyian.chunks.model.UnifiedTransferKey

/**
 * Supplies an exact transfer's already-known file list as *local classification evidence*.
 *
 * A multi-file torrent is usually named after its folder ("Hackers (1995)"), which alone
 * cannot distinguish a film from a photo set or archive. Its file composition (".mkv",
 * episode-numbered files, ".flac", ...) can. File paths only influence the local
 * [MediaRecognizer] kind/confidence: provider queries are built from the transfer name's
 * own title/year/season/episode ([MediaQuerySanitizer.fromRecognition]), so paths and
 * filenames are never transmitted. Reading never starts an engine, network or disk I/O.
 */
fun interface MediaFileEvidenceSource {
    /**
     * Call off the main thread and only for a currently authorized exact key. Null means
     * "not known yet" (no engine, unknown job, magnet metadata pending) and is retried later.
     */
    fun files(key: MediaTransferKey): List<MediaFileHint>?

    companion object {
        val NONE = MediaFileEvidenceSource { null }
    }
}

/**
 * The local engine's own in-memory torrent file list for exact `local|<infohash>` keys.
 * Remote rTorrent keys return null: their file lists need an authenticated RPC read that
 * belongs to the inventory host, never to this media component.
 */
internal object LocalEngineMediaFileEvidence : MediaFileEvidenceSource {
    /** Composition needs a representative sample, not every file of a 50,000-file archive. */
    const val MAX_FILES = 4_096
    override fun files(key: MediaTransferKey): List<MediaFileHint>? {
        val owner = key.localOwner() ?: return null
        val locator = owner.identity.legacyLocator()
        // current() never starts the engine or its listening socket.
        val engine = LocalEngineHolder.current() ?: return null
        return runCatching {
            synchronized(engine) {
                val before = engine.status(locator) ?: return null
                if (!before.metadataKnown || before.nativeReviewToken.isBlank() ||
                    UnifiedTransferKey.fromLocal(owner.environment, before) != owner) return null
                val files = engine.files(locator, MAX_FILES) ?: return null
                val after = engine.status(locator) ?: return null
                if (!after.metadataKnown || after.nativeReviewToken != before.nativeReviewToken ||
                    UnifiedTransferKey.fromLocal(owner.environment, after) != owner) return null
                files
            }
        }.getOrNull()?.takeIf { LocalEngineHolder.current() === engine }
            ?.map { MediaFileHint(it.path, it.sizeBytes) }
    }
}

/**
 * Bounded memo of file-informed recognition per exact transfer and original name. A torrent's
 * file list is fixed by its infohash, so one successful read per process suffices; a renamed
 * original (different name) is recomputed. In memory only: nothing about files is persisted.
 */
internal class MediaFileEvidenceCache(private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {
    private class Entry(val name: String, val recognition: MediaRecognition)

    private val entries = object : LinkedHashMap<MediaTransferKey, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<MediaTransferKey, Entry>) = size > maxEntries
    }

    @Synchronized
    fun get(key: MediaTransferKey, name: String): MediaRecognition? =
        entries[key]?.takeIf { it.name == name }?.recognition

    /** Returns true when this changed what is known for [key]. */
    @Synchronized
    fun put(key: MediaTransferKey, name: String, recognition: MediaRecognition): Boolean {
        val prior = entries[key]
        if (prior != null && prior.name == name && prior.recognition == recognition) return false
        entries[key] = Entry(name, recognition)
        return true
    }

    /** Each key's original name and file-informed kind, for browsing by type. */
    @Synchronized
    fun kinds(): Map<MediaTransferKey, Pair<String, MediaKind>> = entries.mapValues { (_, e) -> e.name to e.recognition.kind }

    @Synchronized
    fun clear() = entries.clear()

    companion object {
        /** Matches the bounded Similar Transfers inventory; one recognition is a few hundred bytes. */
        const val DEFAULT_MAX_ENTRIES = 5_000
    }
}
