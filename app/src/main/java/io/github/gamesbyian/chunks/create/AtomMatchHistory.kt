package io.github.gamesbyian.chunks.create

import android.util.AtomicFile
import io.github.gamesbyian.chunks.rpc.readAtMost
import io.github.gamesbyian.chunks.storage.sha256
import io.github.gamesbyian.chunks.storage.writeDurableRecord
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.format.DateTimeParseException

/** Optional local evidence only. Never supplies a link or grants a network action. */
internal object AtomMatchHistory {
    // Includes the signed year and fractional seconds for the full Instant range.
    private const val MAX_TIME_BYTES = 40
    private val digestPattern = Regex("[a-f0-9]{64}")

    private fun file(directory: File, url: String, digest: String): AtomicFile? {
        if (publicAtomAddress(url) == null || !digestPattern.matches(digest)) return null
        val key = sha256("public-atom-v1\n$url\n$digest".encodeToByteArray())
        return AtomicFile(File(directory, "atom-$key"))
    }

    private fun read(file: AtomicFile): Instant? = try {
        val bytes = file.openRead().use { it.readAtMost(MAX_TIME_BYTES + 1) }
        if (bytes.size > MAX_TIME_BYTES) null else Instant.parse(bytes.decodeToString())
    } catch (_: IOException) {
        null
    } catch (_: DateTimeParseException) {
        null
    } catch (_: SecurityException) {
        null
    }

    @Synchronized fun read(directory: File, url: String, digest: String): Instant? =
        file(directory, url, digest)?.let(::read)

    @Synchronized fun remember(directory: File, url: String, digest: String, time: Instant): Boolean {
        val file = file(directory, url, digest) ?: return false
        val previous = read(file)
        if (previous != null && previous > time) return false
        return try {
            file.writeDurableRecord { it.write(time.toString().encodeToByteArray()) }
            read(file) == time
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    @Synchronized fun forget(directory: File, url: String, digest: String, expected: Instant): Boolean {
        val file = file(directory, url, digest) ?: return false
        if (read(file) != expected) return false
        file.delete()
        return !file.baseFile.exists() && read(file) == null
    }
}
