package io.github.gamesbyian.chunks.create

import android.util.AtomicFile
import io.github.gamesbyian.chunks.storage.sha256
import java.io.File
import java.time.Instant

/** Optional local evidence only. Never supplies a link or grants a network action. */
internal object AtomMatchHistory {
    private fun file(directory: File, url: String, digest: String): AtomicFile {
        require(publicAtomAddress(url) != null && digest.matches(Regex("[a-f0-9]{64}")))
        val key = sha256("public-atom-v1\n$url\n$digest".encodeToByteArray())
        return AtomicFile(File(directory, "atom-$key"))
    }

    @Synchronized fun read(directory: File, url: String, digest: String): Instant? = try {
        Instant.parse(file(directory, url, digest).readFully().decodeToString())
    } catch (_: Exception) { null }

    @Synchronized fun remember(directory: File, url: String, digest: String, time: Instant): Boolean {
        return try {
            val file = file(directory, url, digest)
            val previous = read(directory, url, digest)
            if (previous != null && previous > time) return false
            val stream = file.startWrite()
            try {
                stream.write(time.toString().encodeToByteArray())
                file.finishWrite(stream)
            } catch (e: Exception) {
                file.failWrite(stream)
                throw e
            }
            read(directory, url, digest) == time
        } catch (_: Exception) { false }
    }

    @Synchronized fun forget(directory: File, url: String, digest: String, expected: Instant): Boolean {
        if (read(directory, url, digest) != expected) return false
        val file = file(directory, url, digest)
        file.delete()
        return !file.baseFile.exists() && read(directory, url, digest) == null
    }
}
