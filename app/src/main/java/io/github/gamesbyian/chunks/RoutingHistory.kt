package io.github.gamesbyian.chunks

import android.util.AtomicFile
import io.github.gamesbyian.chunks.storage.readBoundedRecord
import io.github.gamesbyian.chunks.storage.writeDurableRecord
import io.github.gamesbyian.chunks.media.TransferMediaController.CarriedArt
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.FullJob
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.storage.sha256
import io.github.gamesbyian.chunks.rpc.LateRoute
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow

/** Historical, directional observations only. Never a command ticket or authority to release a write fence. */
internal class RoutingHistory(root: File, source: String, target: String, hash: String) {
    enum class Copy { REQUESTED, VERIFIED, REFUSED, UNCONFIRMED }
    enum class Match { SUGGESTED, OVERRIDE, MANUAL, AUTOMATIC }
    enum class Seen { UNCHECKED, BOTH, SOURCE_ONLY, TARGET_ONLY, NEITHER }
    enum class Directory { UNKNOWN, SAME, DIFFERENT }
    data class Check(val source: ClientRunState?, val destination: ClientRunState?, val directory: Directory) {
        val seen get() = when {
            source != null && destination != null -> Seen.BOTH
            source != null -> Seen.SOURCE_ONLY
            destination != null -> Seen.TARGET_ONLY
            else -> Seen.NEITHER
        }
    }
    data class Entry(val id: UUID, val at: Long, val match: Match, val copy: Copy,
                     val seen: Seen = Seen.UNCHECKED, val checkedAt: Long = 0,
                     val evidence: LateRoute.Evidence? = null,
                     val alias: TransferAliasStore.MoveAliasCarry? = null, val check: Check? = null,
                     val art: CarriedArt? = null, val pendingNames: List<PendingRouteName> = emptyList()) {
        init {
            require(pendingNames.size <= 32 && pendingNames.distinctBy { it.index }.size == pendingNames.size)
            require(pendingNames.isEmpty() || (copy == Copy.VERIFIED && match != Match.AUTOMATIC))
        }
        init {
            require(check == null || check.seen == seen)
            if (check != null && check.directory != Directory.UNKNOWN) require(check.destination != null && evidence != null)
        }
        init {
            require(evidence == null || match == Match.AUTOMATIC)
            require(match != Match.AUTOMATIC || copy != Copy.VERIFIED || evidence != null)
            require((alias == null && art == null) || copy == Copy.VERIFIED)
        }
        fun encode() = (if (pendingNames.isEmpty()) "" else "5|" + pendingNames.joinToString(";") { it.encode() } + "|") +
            (art?.let { "4|$it|" } ?: "") +
            "${if (check == null) 2 else 3}|$id|$at|$match|$copy|$seen|$checkedAt|${alias ?: "-"}" +
            (evidence?.run { "|$revision|$kind|$confidence|$ruleDigest|$placeDigest" } ?: "") +
            (check?.run { "|${source ?: "-"}|${destination ?: "-"}|$directory" } ?: "")
    }

    companion object {
        // The largest supported row carries 32 pairs of 160-character ASCII filenames and fixed receipt fields.
        private const val MAX_RECORD_BYTES = 16 * 1024
        private val lock = Any()
        val revision = MutableStateFlow(0L)

        fun decode(raw: String): Entry {
            val data = raw.split('|')
            val names = if (data.first() == "5") data[1].split(';').map { PendingRouteName.decode(it) } else emptyList()
            val encoded = if (names.isEmpty()) data else data.drop(2)
            val art = if (encoded.first() == "4") {
                require(encoded.getOrNull(2) in setOf("2", "3"))
                CarriedArt.valueOf(encoded[1])
            } else null
            val parts = if (art == null) encoded else encoded.drop(2)
            val check = if (parts.first() == "3") {
                require(parts.size == 11 || parts.size == 16)
                fun state(field: String) = if (field == "-") null else ClientRunState.valueOf(field)
                Check(state(parts[parts.size - 3]), state(parts[parts.size - 2]), Directory.valueOf(parts.last()))
            } else null
            val fields = if (check == null) parts else parts.dropLast(3)
            require((fields.size == 7 && fields[0] == "1") ||
                (fields.size in setOf(8, 13) && fields[0] in setOf("2", "3")))
            val proof = if (fields.size == 13) LateRoute.Evidence(fields[8].toLong(),
                SmartRoutingPreview.Kind.valueOf(fields[9]), fields[10].toInt(), fields[11], fields[12]) else null
            val alias = fields.getOrNull(7)?.takeUnless { it == "-" }?.let { TransferAliasStore.MoveAliasCarry.valueOf(it) }
            return Entry(UUID.fromString(fields[1]), fields[2].toLong(), Match.valueOf(fields[3]),
                Copy.valueOf(fields[4]), Seen.valueOf(fields[5]), fields[6].toLong(), proof, alias, check, art, names).also {
                require(it.at > 0 && it.checkedAt >= 0 && (it.seen == Seen.UNCHECKED) == (it.checkedAt == 0L))
            }
        }

        /**
         * The same separate reads for a v2 or hybrid job. Each port answers only for the complete
         * identity, returns null only for a confirmed absence and throws when it cannot tell.
         */
        suspend fun inspectFull(current: () -> Boolean,
                                from: suspend () -> FullJob?, to: suspend () -> FullJob?): Check? {
            if (!current()) return null
            val a = from()
            if (!current()) return null
            val b = to()
            if (!current()) return null
            return Check(a?.runState, b?.runState, Directory.UNKNOWN)
        }

        suspend fun inspect(hash: String, current: () -> Boolean,
                            from: suspend () -> ClientTorrent?, to: suspend () -> ClientTorrent?,
                            evidence: LateRoute.Evidence? = null): Check? {
            if (!current()) return null
            val a = from()
            if (!current() || a != null && (a.hash != hash || a.reportedBep52 != null)) return null
            val b = to()
            if (!current() || b != null && (b.hash != hash || b.reportedBep52 != null)) return null
            val folder = b?.downloadDirectory
            val directory = when {
                evidence == null || folder.isNullOrBlank() -> Directory.UNKNOWN
                sha256("$hash:$folder".encodeToByteArray()) == evidence.placeDigest -> Directory.SAME
                else -> Directory.DIFFERENT
            }
            return Check(a?.runState, b?.runState, directory)
        }
    }

    private val key = sha256("${source.length}:$source${target.length}:$target:$hash".toByteArray())
    private val file = AtomicFile(File(root, "job-route-$key"))
    private val priorAutomatic = AtomicFile(File(root, "job-route-automatic-$key"))
    private fun load(file: AtomicFile = this.file): Entry? = if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists())
        decode(file.readBoundedRecord(MAX_RECORD_BYTES).decodeToString(throwOnInvalidSequence = true)) else null

    fun read() = synchronized(lock) { runCatching { load() } }

    class Review(val latest: Entry?, val earlierAutomatic: Entry?, val unreadable: Boolean)

    /** The last attempt and the earlier automatic dispatch belong to one exact direction and read. */
    fun review(): Review = synchronized(lock) {
        val latest = runCatching { load() }
        val earlier = runCatching { load(priorAutomatic) }
        Review(latest.getOrNull(), earlier.getOrNull(), latest.isFailure || earlier.isFailure)
    }

    private fun save(entry: Entry, file: AtomicFile = this.file): Entry {
        file.writeDurableRecord { it.write(entry.encode().toByteArray()) }
        check(load(file) == entry)
        revision.value++
        return entry
    }

    fun begin(match: Match): Entry? = synchronized(lock) {
        runCatching {
            val old = load() // Preserve an unreadable record.
            if (match == Match.AUTOMATIC) {
                if (load(priorAutomatic) != null || old != null && old.copy != Copy.REFUSED)
                    return@synchronized null
            } else if (old?.match == Match.AUTOMATIC && old.copy != Copy.REFUSED) {
                // An explicit manual action may replace the visible latest result, but even a
                // refused manual attempt must leave the automatic dispatch block in force.
                save(old, priorAutomatic)
            }
            save(Entry(UUID.randomUUID(), System.currentTimeMillis(), match, Copy.REQUESTED))
        }.getOrNull()
    }

    fun record(expected: Entry, proof: LateRoute.Evidence): Boolean = synchronized(lock) {
        runCatching {
            check(load() == expected && expected.match == Match.AUTOMATIC &&
                expected.copy == Copy.REQUESTED && expected.evidence == null)
            save(expected.copy(evidence = proof))
        }.isSuccess
    }

    fun settle(expected: Entry, result: Copy, alias: TransferAliasStore.MoveAliasCarry?,
               art: CarriedArt? = null, names: List<PendingRouteName> = emptyList(),
               current: () -> Boolean = { true }): Boolean = synchronized(lock) {
        runCatching {
            val active = requireNotNull(load())
            check(active.id == expected.id && active.copy == Copy.REQUESTED && result != Copy.REQUESTED)
            save(active.copy(copy = result, alias = alias, art = art, pendingNames = if (current()) names else emptyList()))
        }.isSuccess
    }

    fun forgetNames(expected: Entry, current: () -> Boolean): Boolean = synchronized(lock) {
        runCatching {
            check(expected.pendingNames.isNotEmpty() && load() == expected && current())
            save(expected.copy(pendingNames = emptyList()))
        }.isSuccess
    }

    fun update(expected: Entry, observed: Check): Boolean = synchronized(lock) {
        runCatching {
            check(load() == expected)
            save(expected.copy(seen = observed.seen, check = observed, checkedAt = System.currentTimeMillis()))
        }.isSuccess
    }
}
