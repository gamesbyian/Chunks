package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.engine.deviceCommand
import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalPeerBlocklist
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import org.json.JSONObject

/** Where a blocklist came from, kept with it so the person can see exactly what is applied (F04.12). */
internal data class LocalBlocklistProvenance(
    val name: String,
    /** SHA-256 of the file exactly as chosen. */
    val sourceSha256: String,
    val importedAtMillis: Long,
    val ranges: Int,
    val v4Addresses: Long,
    val lines: Int,
    val skippedLines: Int,
    val allowEntries: Int,
    val coversPrivate: Boolean
)

internal interface LocalBlocklistJournal {
    /** The saved list and its provenance; null when none is saved. */
    fun read(): Pair<LocalPeerBlocklist, LocalBlocklistProvenance>?
    /** Durable before returning true. */
    fun save(list: LocalPeerBlocklist, provenance: LocalBlocklistProvenance): Boolean
    /** Durable before returning true. */
    fun clear(): Boolean
}

internal sealed interface LocalBlocklistStatus {
    data object Empty : LocalBlocklistStatus
    data object Damaged : LocalBlocklistStatus
    data class Saved(val provenance: LocalBlocklistProvenance) : LocalBlocklistStatus
}

/** One private binary copy of the parsed ranges, plus provenance and the copy's own checksum in preferences. */
internal class LocalBlocklistStore(context: Context) : LocalBlocklistJournal {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val file = File(context.applicationContext.filesDir, FILE)

    override fun read(): Pair<LocalPeerBlocklist, LocalBlocklistProvenance>? =
        prefs.getString(K_META, null)?.let(::decode)

    fun status(): LocalBlocklistStatus {
        val json = prefs.getString(K_META, null) ?: return LocalBlocklistStatus.Empty
        val provenance = decode(json)?.second ?: return LocalBlocklistStatus.Damaged
        return LocalBlocklistStatus.Saved(provenance)
    }

    private fun decode(json: String): Pair<LocalPeerBlocklist, LocalBlocklistProvenance>? {
        return try {
            val meta = JSONObject(json)
            val bytes = file.readBytes()
            if (sha256(bytes) != meta.getString("stored_sha256")) return null
            val list = LocalPeerBlocklist.read(bytes.inputStream()) ?: return null
            list to LocalBlocklistProvenance(meta.getString("name"), meta.getString("source_sha256"),
                meta.getLong("imported_at"), meta.getInt("ranges"), meta.getLong("v4_addresses"), meta.getInt("lines"),
                meta.getInt("skipped"), meta.getInt("allow"), meta.getBoolean("covers_private"))
        } catch (_: Exception) { null }
    }

    override fun save(list: LocalPeerBlocklist, provenance: LocalBlocklistProvenance): Boolean = try {
        val bytes = ByteArrayOutputStream().also(list::write).toByteArray()
        val tmp = File(file.parentFile, "$FILE.tmp")
        FileOutputStream(tmp).use { out -> out.write(bytes); out.fd.sync() }
        if (!tmp.renameTo(file)) false
        else prefs.edit().putString(K_META, JSONObject()
            .put("name", provenance.name).put("source_sha256", provenance.sourceSha256)
            .put("imported_at", provenance.importedAtMillis).put("ranges", provenance.ranges)
            .put("v4_addresses", provenance.v4Addresses).put("lines", provenance.lines)
            .put("skipped", provenance.skippedLines).put("allow", provenance.allowEntries)
            .put("covers_private", provenance.coversPrivate).put("stored_sha256", sha256(bytes)).toString()).commit()
    } catch (_: Exception) { false }

    override fun clear(): Boolean {
        // Forget the provenance first: a leftover ranges file without it is never applied.
        if (!prefs.edit().remove(K_META).commit()) return false
        file.delete()
        return true
    }

    companion object {
        const val PREFS = "chunks_local_peer_blocklist_v1"
        private const val FILE = "peer_blocklist_v1.bin"
        private const val K_META = "meta"
        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

internal object LocalPeerBlocklists {
    sealed interface Review {
        class Ready(val list: LocalPeerBlocklist, val provenance: LocalBlocklistProvenance) : Review
        data class Refused(val reason: String) : Review
    }

    sealed interface Result {
        /** Saved and read back from libtorrent's filter. */
        object Applied : Result
        /** Saved, but the running engine did not confirm it; it is applied at the next engine start. */
        object SavedNotConfirmed : Result
        data class Refused(val reason: String) : Result
    }

    /** Parses one chosen file; nothing is saved or applied. */
    fun review(name: String, input: InputStream, now: Long): Review {
        val digest = MessageDigest.getInstance("SHA-256")
        val parsed = DigestInputStream(input, digest).use { LocalPeerBlocklist.parse(it) }
        return when (parsed) {
            is LocalPeerBlocklist.Parse.Refused -> Review.Refused(parsed.reason)
            is LocalPeerBlocklist.Parse.Ready -> Review.Ready(parsed.list, LocalBlocklistProvenance(
                name.take(120), digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }, now,
                parsed.list.rangeCount, parsed.list.v4Addresses, parsed.lines, parsed.skipped, parsed.allowEntries,
                parsed.list.coversPrivate))
        }
    }

    /** Saved first (a block errs on the side of blocking), then applied with readback. */
    fun use(engine: LocalTorrentEngine?, store: LocalBlocklistJournal, review: Review.Ready): Result =
        deviceCommand(TransferActionKind.CLIENT_CONNECTION, ::recorded) { useNow(engine, store, review) }

    private fun recorded(result: Result) = when (result) {
        Result.Applied -> TransferActionResult.VERIFIED
        Result.SavedNotConfirmed -> TransferActionResult.UNCERTAIN
        is Result.Refused -> TransferActionResult.REFUSED
    }

    private fun useNow(engine: LocalTorrentEngine?, store: LocalBlocklistJournal, review: Review.Ready): Result {
        if (!store.save(review.list, review.provenance)) return Result.Refused("The blocklist could not be saved, so nothing was blocked.")
        return if (engine != null && engine.setPeerBlocklist(review.list)) Result.Applied else Result.SavedNotConfirmed
    }

    /** Forgotten first, so it is never reapplied, then removed from the running filter with readback. */
    fun remove(engine: LocalTorrentEngine?, store: LocalBlocklistJournal): Result =
        deviceCommand(TransferActionKind.CLIENT_CONNECTION, ::recorded) { removeNow(engine, store) }

    private fun removeNow(engine: LocalTorrentEngine?, store: LocalBlocklistJournal): Result {
        if (!store.clear()) return Result.Refused("The change could not be saved, so the blocklist is still in use.")
        return if (engine != null && engine.setPeerBlocklist(null)) Result.Applied else Result.SavedNotConfirmed
    }

    /** At engine start: the saved list, if any. A damaged copy is not applied. */
    fun apply(engine: LocalTorrentEngine, store: LocalBlocklistJournal): Boolean =
        store.read()?.let { engine.setPeerBlocklist(it.first) } ?: true
}
