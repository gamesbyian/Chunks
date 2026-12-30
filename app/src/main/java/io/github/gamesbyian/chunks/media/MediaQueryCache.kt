package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.model.MediaMetadataCacheKey
import io.github.gamesbyian.chunks.model.MediaMetadataCacheReceipt
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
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
        return MediaMetadataCacheKey(provider, "query", digest.toHexString(0, 16))
    }
}

/** Keeps the most recently observed answers. Cache hits do not change their order. */
open class InMemoryMediaQueryCache(private val maxEntries: Int = 600) : MediaQueryCache {
    protected val entries = LinkedHashMap<MediaMetadataCacheKey, CachedLookup>()
    @Synchronized override fun get(key: MediaMetadataCacheKey) = entries[key]
    @Synchronized override fun putAll(batch: List<CachedLookup>) {
        if (batch.isEmpty()) return
        remember(batch)
        persist()
    }

    protected fun remember(batch: Iterable<CachedLookup>) {
        for (entry in batch) {
            entries.remove(entry.receipt.key)
            entries[entry.receipt.key] = entry
        }
        while (entries.size > maxEntries) entries.remove(entries.keys.first())
    }
    @Synchronized override fun clear() { entries.clear(); persist() }
    override val size: Int @Synchronized get() = entries.size
    protected open fun persist() {}
}

class FileMediaQueryCache(private val file: File, maxEntries: Int = 600) : InMemoryMediaQueryCache(maxEntries) {
    init {
        runCatching {
            if (file.isFile && file.length() <= MAX_FILE_BYTES) {
                // The private snapshot is bounded by encoded bytes. Provider-response limits
                // would reject valid snapshots with long strings or many small typed answers.
                val snapshot = Json.parseUnique(file.readText(), MAX_FILE_BYTES, MAX_FILE_BYTES / 2)
                remember(snapshot["entries"]?.array.orEmpty().mapNotNull { entry ->
                    val receipt = MediaCodec.receipt(entry["r"]) ?: return@mapNotNull null
                    val candidates = entry["c"]?.array.orEmpty().mapNotNull(MediaCodec::candidate)
                    CachedLookup(receipt, candidates)
                })
            }
        }
    }

    override fun persist() {
        val newestFirst = ArrayList<ByteArray>(entries.size)
        var remaining = MAX_FILE_BYTES - HEADER.size - FOOTER.size
        for (entry in entries.values.toList().asReversed()) {
            val encoded = Json.obj(
                "r" to MediaCodec.receipt(entry.receipt),
                "c" to Json.arr(entry.candidates.map(MediaCodec::candidate)),
            ).encode().toByteArray(Charsets.UTF_8)
            val separator = if (newestFirst.isEmpty()) 0 else 1
            if (encoded.size > MAX_FILE_BYTES - HEADER.size - FOOTER.size) continue
            if (encoded.size > remaining - separator) break
            newestFirst.add(encoded)
            remaining -= encoded.size + separator
        }
        MediaFiles.atomicWrite(file) { staged ->
            val output = staged.buffered()
            output.write(HEADER)
            for ((index, bytes) in newestFirst.asReversed().withIndex()) {
                if (index > 0) output.write(','.code)
                output.write(bytes)
            }
            output.write(FOOTER)
            output.flush()
        }
    }

    private companion object {
        const val MAX_FILE_BYTES = 4_000_000
        val HEADER = """{"v":1,"entries":[""".toByteArray(Charsets.UTF_8)
        val FOOTER = "]}".toByteArray(Charsets.UTF_8)
    }
}

internal object MediaFiles {
    class UnconfirmedReplacement(cause: IOException) : IOException(cause)

    fun atomicWrite(file: File, text: String, durable: Boolean = true) =
        atomicWrite(file, text.toByteArray(Charsets.UTF_8), durable)

    fun atomicWrite(file: File, bytes: ByteArray, durable: Boolean = true) =
        atomicWrite(file, durable) { it.write(bytes) }

    /** Replace within the same directory. Sync both staged bytes and the entry for retained decisions. */
    fun atomicWrite(file: File, durable: Boolean = true, write: (OutputStream) -> Unit) {
        val target = file.absoluteFile.toPath()
        val parent = target.parent
        Files.createDirectories(parent)
        val staged = Files.createTempFile(parent, ".media-", ".tmp")
        try {
            val directory = if (durable) FileChannel.open(parent, READ) else null
            directory.use {
                FileOutputStream(staged.toFile()).use { output ->
                    write(output)
                    if (durable) output.fd.sync()
                }
                Files.move(staged, target, ATOMIC_MOVE, REPLACE_EXISTING)
                try {
                    directory?.force(true)
                } catch (failure: IOException) {
                    throw UnconfirmedReplacement(failure)
                }
            }
        } finally {
            staged.toFile().delete()
        }
    }
}
