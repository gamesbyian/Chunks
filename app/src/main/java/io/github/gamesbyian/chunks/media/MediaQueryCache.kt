package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey
import io.github.gamesbyian.chunks.model.MediaMetadataCacheReceipt
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest

/** A cached provider answer for one sanitized query: receipt + (for VERIFIED) normalized candidates. */
data class CachedLookup(val receipt: MediaMetadataCacheReceipt, val candidates: List<MediaCandidate>)

interface MediaQueryCache {
    fun get(key: MediaMetadataCacheKey): CachedLookup?
    fun put(entry: CachedLookup) = putAll(listOf(entry))
    fun putAll(batch: List<CachedLookup>)
    fun clear()
    val size: Int
}

object MediaQueryKeys {
    /** The query text itself is never a cache filename or key: only a digest of its canonical form. */
    fun of(provider: String, query: MediaLookupQuery, alternate: Boolean = false): MediaMetadataCacheKey {
        // Punctuation can affect the provider's answer even for equivalent comparison forms.
        val canonical = if (alternate) "${query.canonical}|variant|${query.title}" else query.canonical
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return MediaMetadataCacheKey(provider, "query", digest.take(16).joinToString("") { "%02x".format(it) })
    }
}

/** Bounded LRU (by observation time) cache; optionally persisted to one app-private JSON file. */
open class InMemoryMediaQueryCache(private val maxEntries: Int = 600) : MediaQueryCache {
    protected val entries = LinkedHashMap<MediaMetadataCacheKey, CachedLookup>()
    @Synchronized override fun get(key: MediaMetadataCacheKey) = entries[key]
    @Synchronized override fun putAll(batch: List<CachedLookup>) {
        if (batch.isEmpty()) return
        for (entry in batch) {
            entries.remove(entry.receipt.key)
            entries[entry.receipt.key] = entry
        }
        while (entries.size > maxEntries) entries.remove(entries.keys.first())
        persist()
    }
    @Synchronized override fun clear() { entries.clear(); persist() }
    override val size: Int @Synchronized get() = entries.size
    protected open fun persist() {}
}

class FileMediaQueryCache(private val file: File, maxEntries: Int = 600) : InMemoryMediaQueryCache(maxEntries) {
    init {
        runCatching {
            if (file.isFile && file.length() < 4_000_000) {
                Json.parse(file.readText())["entries"]?.array?.forEach { e ->
                    val r = MediaCodec.receipt(e["r"]) ?: return@forEach
                    entries[r.key] = CachedLookup(r, e["c"]?.array?.mapNotNull { MediaCodec.candidate(it) } ?: emptyList())
                }
            }
        }
    }

    override fun persist() {
        val json = Json.obj("v" to Json.num(1), "entries" to Json.arr(entries.values.map {
            Json.obj("r" to MediaCodec.receipt(it.receipt), "c" to Json.arr(it.candidates.map(MediaCodec::candidate)))
        }))
        MediaFiles.atomicWrite(file, json.encode())
    }
}

internal object MediaFiles {
    class UnconfirmedReplacement(cause: IOException) : IOException(cause)

    fun atomicWrite(file: File, text: String) = atomicWrite(file, text.toByteArray(Charsets.UTF_8))

    /** Sync staged bytes, replace within the same directory, then sync the directory entry. */
    fun atomicWrite(file: File, bytes: ByteArray) {
        val target = file.absoluteFile.toPath()
        val parent = target.parent
        Files.createDirectories(parent)
        val staged = Files.createTempFile(parent, ".media-", ".tmp")
        try {
            FileChannel.open(parent, READ).use { directory ->
                FileOutputStream(staged.toFile()).use { output ->
                    output.write(bytes)
                    output.fd.sync()
                }
                Files.move(staged, target, ATOMIC_MOVE, REPLACE_EXISTING)
                try {
                    directory.force(true)
                } catch (failure: IOException) {
                    throw UnconfirmedReplacement(failure)
                }
            }
        } finally {
            staged.toFile().delete()
        }
    }
}
