package io.github.gamesbyian.chunks

import android.os.Environment
import android.os.StatFs
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import io.github.gamesbyian.chunks.engine.LocalArchivePiecePlan
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** RAR and 7z hold a private decoded stage while streaming new Downloads rows. */
internal object LocalArchiveSpace {
    fun free(path: File): Long? = try {
        StatFs(path.absolutePath).let { fs ->
            val total = fs.totalBytes
            fs.availableBytes.takeIf { total > 0 && it in 0L..total }
        }
    } catch (_: Exception) { null }

    fun downloads(): Long? = try {
        free(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
    } catch (_: Exception) { null }

    // The decoder already budgets for two copies. Check the actual publication volume
    // again after private staging, even when Downloads and the cache are on different mounts.
    fun fits(output: Long, free: Long? = downloads()): Boolean =
        output >= 0 && free != null && free >= 64L * 1024 * 1024 && output <= free - 64L * 1024 * 1024

    fun report(input: Long, decoded: Long, output: Long, cache: Long?, shared: Long?): String {
        val temporary = if (input <= LocalArchivePiecePlan.CaptureBudget.DISK.selectedBytes) input else 0L
        val privatePeak = Math.addExact(temporary, decoded)
        val peak = Math.addExact(privatePeak, output)
        return buildList {
            add("Estimated additional space for this save · up to $privatePeak private bytes and $output Downloads bytes.")
            add("Peak on one volume · $peak bytes before filesystem overhead.")
            add(cache?.let { "Private storage available · $it bytes" } ?: "Private storage space unknown")
            add(shared?.let { "Downloads available · $it bytes" } ?: "Downloads space unknown")
            if (shared != null && !fits(output, shared)) add("New outputs may exceed the Downloads safety margin. Free space or choose fewer files.")
            else if (cache != null && cache < privatePeak) add("Private staging may exceed available space.")
            add("Previously saved files may need less space. The source stays in place.")
        }.joinToString("\n")
    }
}

@Composable
internal fun ArchiveSpaceReview(input: Long, decoded: Long, output: Long) {
    val app = LocalContext.current.applicationContext
    androidx.compose.runtime.key(input, decoded, output) {
        val text by produceState("Checking storage…") {
            value = withContext(Dispatchers.IO) {
                LocalArchiveSpace.report(input, decoded, output, LocalArchiveSpace.free(app.cacheDir),
                    LocalArchiveSpace.downloads())
            }
        }
        Text(text, style = MaterialTheme.typography.bodySmall)
    }
}
