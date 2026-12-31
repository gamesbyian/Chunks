package io.github.gamesbyian.chunks

import android.system.Os
import android.system.OsConstants
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.Units
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O104: private partial copies left by SFTP and WebDAV reads that stopped, kept so the read can continue. One whose
 * delivery is never tried again would otherwise stay until Android clears the cache. Only these exact cache names are
 * ever listed; [RetrievalCheckpoint] still reviews the checkpoint of one receipt.
 *
 * A copy that is being written is recent, so it is not listed. If a read continues between the check and the removal,
 * it fails its own checks and starts again: these files hold nothing that is not also at the server.
 */
internal object LocalUnfinishedCopies {
    private const val MAX_LISTED = 1_000
    const val IDLE_MILLIS = 15L * 60 * 1000
    private val NAME = Regex("(?:dav|sftp)-(?:[0-9a-f]{32}|[0-9a-f]{64})\\.part")

    data class Entry(val name: String, val size: Long, val allocated: Long, val device: Long, val inode: Long, val modified: Long)

    /** [recent] were written in the last [IDLE_MILLIS] and may still be in use. */
    data class Found(val idle: List<Entry>, val recent: Int) {
        val allocated get() = idle.sumOf { it.allocated }
    }

    internal fun entry(file: File): Entry? = try {
        val seen = Os.lstat(file.path)
        if (!OsConstants.S_ISREG(seen.st_mode) || seen.st_nlink != 1L || seen.st_uid != android.os.Process.myUid()) null
        else Entry(file.name, seen.st_size, seen.st_blocks * 512, seen.st_dev, seen.st_ino, seen.st_mtime)
    } catch (_: android.system.ErrnoException) { null }

    /** Null when the cache folder could not be read. */
    fun find(cache: File, now: Long = System.currentTimeMillis(), read: (File) -> Entry? = ::entry): Found? {
        val names = cache.list() ?: return null
        val entries = names.filter(NAME::matches).take(MAX_LISTED).mapNotNull { read(File(cache, it)) }
        // A time in the future is not evidence that a file is idle.
        val (idle, recent) = entries.partition { now - it.modified * 1000 >= IDLE_MILLIS }
        return Found(idle.sortedByDescending { it.allocated }, recent.size)
    }

    /** Removes only files still exactly as reviewed. Returns those confirmed gone. */
    fun remove(cache: File, reviewed: List<Entry>, read: (File) -> Entry? = ::entry, current: () -> Boolean): List<Entry> = reviewed.filter { expected ->
        val file = File(cache, expected.name)
        current() && NAME.matches(expected.name) && read(file) == expected && file.delete() && !file.exists()
    }
}

@Composable
internal fun LocalUnfinishedCopiesPanel() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var found by remember { mutableStateOf<LocalUnfinishedCopies.Found?>(null) }
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    fun work(action: suspend () -> Unit) {
        if (working) return
        working = true
        scope.launch { try { action() } finally { working = false } }
    }
    OutlinedButton(onClick = {
        work {
            val seen = withContext(Dispatchers.IO) { LocalUnfinishedCopies.find(context.cacheDir) }
            found = seen?.takeIf { it.idle.isNotEmpty() }
            message = when {
                seen == null -> tr("local_unfinished_copies.couldnt_check_for_unfinished_copies", "Couldn't check for unfinished copies.")
                seen.idle.isNotEmpty() -> null
                seen.recent > 0 -> tr("local_unfinished_copies.only_copies_used_in_the_last_15",
                    "Only copies used in the last 15 minutes. They are left alone.")
                else -> tr("local_unfinished_copies.no_unfinished_copies", "No unfinished copies.")
            }
        }
    }, enabled = !working, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("unfinished-copies.check")) {
        GlyphLabel(R.drawable.chunks_glyph_copy, tr("local_unfinished_copies.check_unfinished_server_copies",
            "Check unfinished server copies"))
    }
    found?.let { shown ->
        UnfinishedCopies(shown, !working, { found = null }) {
            work {
                val text = withContext(Dispatchers.IO) {
                    val gone = LocalUnfinishedCopies.remove(context.cacheDir, shown.idle) { isActive }
                    tr("local_unfinished_copies.removed_of_unfinished_copies_the_rest_changed",
                        "Removed {goneCount} of {idleCount} unfinished copies · {sumOf}.{goneCount2, select, yes { The rest changed " +
                        "or could not be removed.} other {}}",
                        gone.size, shown.idle.size, Units.bytes(gone.sumOf { it.allocated }), gone.size < shown.idle.size)
                }
                found = null
                message = text
            }
        }
    }
    message?.let {
        Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("unfinished-copies.message"))
    }
}

@Composable
private fun UnfinishedCopies(found: LocalUnfinishedCopies.Found, enabled: Boolean, keep: () -> Unit, remove: () -> Unit) {
    val count = found.idle.size
    Text(tr("local_unfinished_copies.unfinished_copy_chunks_keeps_the_part_it",
        "{count} unfinished {count, plural, one {copy} other {copies}} · {allocated}. Chunks keeps the part it already read from an " +
        "SFTP or WebDAV server so the copy can continue. Without it, that copy starts again from the beginning. Your transfers, saved " +
        "files, server files and delivery history are not affected.{detail}",
        count, Units.bytes(found.allocated), (if (found.recent > 0) tr("local_unfinished_copies.used_in_the_last_15_minutes_will",
            " {recent} used in the last 15 minutes will be kept.",
            found.recent) else "")),
        style = MaterialTheme.typography.bodySmall)
    Button(onClick = remove, enabled = enabled, colors = ButtonDefaults.buttonColors(
        containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("unfinished-copies.remove")) {
        Text(if (count == 1) tr("local_unfinished_copies.remove_1_unfinished_copy", "Remove 1 unfinished copy") else tr("local_unfinished_copies.remove_unfinished_copies",
            "Remove {count} unfinished copies",
            count))
    }
    OutlinedButton(onClick = keep, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("common.keep_them",
        "Keep them")) }
}
