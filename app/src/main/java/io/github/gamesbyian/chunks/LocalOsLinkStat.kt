package io.github.gamesbyian.chunks

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.github.gamesbyian.chunks.engine.LocalLinkFacts
import io.github.gamesbyian.chunks.engine.LocalLinkStat

/** F03.20: Android's own lstat for the engine's shared-link review. A missing path is null; other errors throw. */
internal object LocalOsLinkStat : LocalLinkStat {
    override fun lstat(path: String): LocalLinkFacts? {
        val stat = try { Os.lstat(path) } catch (e: ErrnoException) {
            if (e.errno == OsConstants.ENOENT) return null else throw e
        }
        return LocalLinkFacts(stat.st_dev, stat.st_ino, stat.st_nlink, stat.st_size, stat.st_mode)
    }
}
