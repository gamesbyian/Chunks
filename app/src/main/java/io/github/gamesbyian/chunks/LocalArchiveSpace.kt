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
import io.github.gamesbyian.chunks.l10n.tr

/** RAR and 7z hold a private decoded stage while streaming new Downloads rows. */
internal object LocalArchiveSpace {
    private const val MIN_RESERVE = 64L * 1024 * 1024
    private const val MAX_RESERVE = 500L * 1024 * 1024
    private const val SMALL_BUDGET = LocalArchiveOutputManifest.MAX_OUTPUT_BYTES

    /**
     * Half of the space beyond a reserve like Android's low-storage threshold (10% of the volume,
     * at most 500 MiB): one private verified output plus one published copy. When that leaves
     * nothing, small outputs keep the earlier 16 MiB budget if it still fits above 64 MiB.
     */
    fun outputBudget(available: Long, total: Long): Long? {
        val reserve = (total / 10).coerceIn(MIN_RESERVE, MAX_RESERVE)
        val large = ((available - reserve) / 2).coerceAtMost(LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES)
        return when {
            large >= SMALL_BUDGET -> large
            available - 2 * SMALL_BUDGET >= MIN_RESERVE -> SMALL_BUDGET
            else -> null
        }
    }

    fun outputBudget(privateCache: File): Long? = runCatching {
        val space = StatFs(privateCache.absolutePath)
        outputBudget(space.availableBytes, space.totalBytes)
    }.getOrNull()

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
        output >= 0 && free != null && free >= MIN_RESERVE && output <= free - MIN_RESERVE

    fun report(input: Long, decoded: Long, output: Long, cache: Long?, shared: Long?): String {
        val temporary = if (input <= LocalArchivePiecePlan.CaptureBudget.DISK.selectedBytes) input else 0L
        val privatePeak = Math.addExact(temporary, decoded)
        val peak = Math.addExact(privatePeak, output)
        return buildList {
            add(tr("local_archive_space.estimated_additional_space_for_this_save_up",
                "Estimated additional space for this save · up to {privatePeak} private bytes and {output} Downloads bytes.",
                privatePeak, output))
            add(tr("local_archive_space.peak_on_one_volume_bytes_before_filesystem",
                "Peak on one volume · {peak} bytes before filesystem overhead.",
                peak))
            add(cache?.let { tr("local_archive_space.private_storage_available_bytes", "Private storage available · {value} bytes", it) } ?: tr("local_archive_space.private_storage_space_unknown",
                "Private storage space unknown"))
            add(shared?.let { tr("local_archive_space.downloads_available_bytes", "Downloads available · {value} bytes", it) } ?: tr("local_archive_space.downloads_space_unknown",
                "Downloads space unknown"))
            if (shared != null && !fits(output, shared)) add(tr("local_archive_space.new_outputs_may_exceed_the_downloads_safety",
                "New outputs may exceed the Downloads safety margin. Free space or choose fewer files."))
            else if (cache != null && cache < privatePeak) add(tr("local_archive_space.private_staging_may_exceed_available_space",
                "Private staging may exceed available space."))
            add(tr("local_archive_space.previously_saved_files_may_need_less_space",
                "Previously saved files may need less space. The source stays in place."))
        }.joinToString("\n")
    }
}

@Composable
internal fun ArchiveSpaceReview(input: Long, decoded: Long, output: Long) {
    val app = LocalContext.current.applicationContext
    androidx.compose.runtime.key(input, decoded, output) {
        val text by produceState(tr("common.checking_storage", "Checking storage…")) {
            value = withContext(Dispatchers.IO) {
                LocalArchiveSpace.report(input, decoded, output, LocalArchiveSpace.free(app.cacheDir),
                    LocalArchiveSpace.downloads())
            }
        }
        Text(text, style = MaterialTheme.typography.bodySmall)
    }
}
