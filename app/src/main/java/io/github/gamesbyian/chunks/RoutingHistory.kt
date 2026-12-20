package io.github.gamesbyian.chunks

import android.util.AtomicFile
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.storage.sha256
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow

/** Historical, directional observations only. Never a command ticket or authority to release a write fence. */
internal class RoutingHistory(root: File, source: String, target: String, hash: String) {
    enum class Copy { REQUESTED, VERIFIED, REFUSED, UNCONFIRMED }
    enum class Match { SUGGESTED, OVERRIDE, MANUAL }
    enum class Seen { UNCHECKED, BOTH, SOURCE_ONLY, TARGET_ONLY, NEITHER }
    data class Entry(val id: UUID, val at: Long, val match: Match, val copy: Copy,
                     val seen: Seen = Seen.UNCHECKED, val checkedAt: Long = 0) {
        fun encode() = "1|$id|$at|$match|$copy|$seen|$checkedAt"
    }

    companion object {
        private val lock = Any()
        val revision = MutableStateFlow(0L)

        fun decode(raw: String): Entry {
            val fields = raw.split('|')
            require(fields.size == 7 && fields[0] == "1")
            return Entry(UUID.fromString(fields[1]), fields[2].toLong(), Match.valueOf(fields[3]),
                Copy.valueOf(fields[4]), Seen.valueOf(fields[5]), fields[6].toLong()).also {
                require(it.at > 0 && it.checkedAt >= 0 && (it.seen == Seen.UNCHECKED) == (it.checkedAt == 0L))
            }
        }

        suspend fun inspect(hash: String, current: () -> Boolean,
                            from: suspend () -> ClientTorrent?, to: suspend () -> ClientTorrent?): Seen? {
            if (!current()) return null
            val a = from()
            if (!current() || a != null && (a.hash != hash || a.reportedBep52 != null)) return null
            val b = to()
            if (!current() || b != null && (b.hash != hash || b.reportedBep52 != null)) return null
            return when {
                a != null && b != null -> Seen.BOTH
                a != null -> Seen.SOURCE_ONLY
                b != null -> Seen.TARGET_ONLY
                else -> Seen.NEITHER
            }
        }
    }

    private val key = sha256("${source.length}:$source${target.length}:$target:$hash".toByteArray())
    private val file = AtomicFile(File(root, "job-route-$key"))
    private fun load(): Entry? = if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists())
        decode(file.readFully().decodeToString()) else null

    fun read() = synchronized(lock) { runCatching { load() } }

    private fun save(entry: Entry): Entry {
        val stream = file.startWrite()
        try {
            stream.write(entry.encode().toByteArray())
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (error: java.io.IOException) {
            file.failWrite(stream)
            throw error
        }
        check(load() == entry)
        revision.value++
        return entry
    }

    fun begin(match: Match): Entry? = synchronized(lock) {
        runCatching {
            load() // Preserve an unreadable record.
            save(Entry(UUID.randomUUID(), System.currentTimeMillis(), match, Copy.REQUESTED))
        }.getOrNull()
    }

    fun update(expected: Entry, copy: Copy = expected.copy, seen: Seen = expected.seen): Boolean = synchronized(lock) {
        runCatching {
            check(load() == expected)
            save(expected.copy(copy = copy, seen = seen,
                checkedAt = if (seen == Seen.UNCHECKED) 0 else System.currentTimeMillis()))
        }.isSuccess
    }
}
