package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.engine.deviceCommand
import android.content.Context
import android.util.AtomicFile
import io.github.gamesbyian.chunks.engine.LocalPeerBlocklist
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.storage.writeDurableRecord
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.DigestOutputStream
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

/** One checked record owns both the applied ranges and their source review. */
internal class LocalBlocklistStore(context: Context) : LocalBlocklistJournal {
    private val app = context.applicationContext
    private val file = AtomicFile(File(app.filesDir, FILE))
    private val legacyPrefs by lazy { app.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val legacyFile = File(app.filesDir, LEGACY_FILE)

    private data class Saved(val list: LocalPeerBlocklist, val provenance: LocalBlocklistProvenance)
    private data class Record(val saved: Saved?, val checksum: ByteArray)

    override fun read(): Pair<LocalPeerBlocklist, LocalBlocklistProvenance>? = synchronized(lock) {
        runCatching { load()?.let { it.list to it.provenance } }.getOrNull()
    }

    fun status(): LocalBlocklistStatus = synchronized(lock) {
        runCatching { load()?.let { LocalBlocklistStatus.Saved(it.provenance) } ?: LocalBlocklistStatus.Empty }
            .getOrDefault(LocalBlocklistStatus.Damaged)
    }

    private fun load(): Saved? = try {
        readRecord().saved
    } catch (missing: FileNotFoundException) {
        if (file.baseFile.exists() || File(app.filesDir, "$FILE.bak").exists()) throw missing
        readLegacy()
    }

    private fun readRecord(): Record = file.openRead().buffered().use { stream ->
        val digest = MessageDigest.getInstance("SHA-256")
        val hashed = DigestInputStream(stream, digest)
        val input = DataInputStream(hashed)
        check(input.readInt() == MAGIC)
        val saved = when (input.readUnsignedByte()) {
            0 -> null
            1 -> {
                val provenance = JSONObject(input.readUTF()).provenance()
                Saved(requireNotNull(LocalPeerBlocklist.readBody(input)), provenance)
            }
            else -> error("Invalid saved blocklist state")
        }
        hashed.on(false)
        val checksum = ByteArray(32).also(input::readFully)
        check(input.read() == -1 && MessageDigest.isEqual(checksum, digest.digest()))
        Record(saved, checksum)
    }

    private fun readLegacy(): Saved? {
        val meta = legacyPrefs.getString(K_META, null)?.let(::JSONObject) ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
        val list = legacyFile.inputStream().use { stream ->
            requireNotNull(LocalPeerBlocklist.read(DigestInputStream(stream, digest)))
        }
        check(digest.digest().toHexString() == meta.getString("stored_sha256"))
        return Saved(list, meta.provenance())
    }

    override fun save(list: LocalPeerBlocklist, provenance: LocalBlocklistProvenance): Boolean =
        replace(Saved(list, provenance))

    override fun clear(): Boolean = replace(null)

    private fun replace(next: Saved?): Boolean = synchronized(lock) {
        val written = runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            lateinit var checksum: ByteArray
            file.writeDurableRecord { record ->
                val hashed = DigestOutputStream(record, digest)
                val body = DataOutputStream(hashed)
                body.writeInt(MAGIC)
                body.writeByte(if (next == null) 0 else 1)
                if (next != null) {
                    body.writeUTF(next.provenance.json())
                    next.list.write(body)
                }
                checksum = digest.digest()
                record.write(checksum)
            }
            readRecord().checksum.contentEquals(checksum)
        }.getOrDefault(false)
        if (written && legacyPrefs.contains(K_META) && legacyPrefs.edit().remove(K_META).commit()) legacyFile.delete()
        written
    }

    private fun JSONObject.provenance() = LocalBlocklistProvenance(
        getString("name"), getString("source_sha256"), getLong("imported_at"), getInt("ranges"),
        getLong("v4_addresses"), getInt("lines"), getInt("skipped"), getInt("allow"), getBoolean("covers_private")
    )

    private fun LocalBlocklistProvenance.json() = JSONObject()
        .put("name", name).put("source_sha256", sourceSha256).put("imported_at", importedAtMillis)
        .put("ranges", ranges).put("v4_addresses", v4Addresses).put("lines", lines)
        .put("skipped", skippedLines).put("allow", allowEntries).put("covers_private", coversPrivate).toString()

    companion object {
        private val lock = Any()
        private const val PREFS = "chunks_local_peer_blocklist_v1"
        private const val LEGACY_FILE = "peer_blocklist_v1.bin"
        private const val FILE = "peer_blocklist_v2.bin"
        private const val MAGIC = 0x43424c32
        private const val K_META = "meta"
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
                name.take(120), digest.digest().toHexString(), now,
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
