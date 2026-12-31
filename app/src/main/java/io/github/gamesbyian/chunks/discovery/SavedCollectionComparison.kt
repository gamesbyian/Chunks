package io.github.gamesbyian.chunks.discovery

import io.github.gamesbyian.chunks.OutlinedButton
import android.util.AtomicFile
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import io.github.gamesbyian.chunks.create.PublicShareManifest
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.storage.readBoundedRecord
import io.github.gamesbyian.chunks.storage.sha256
import io.github.gamesbyian.chunks.storage.writeDurableRecord
import java.io.File
import java.time.Instant
import kotlinx.coroutines.*

/** One explicitly saved comparison. It cannot produce a source URL, a magnet or an Add draft. */
internal data class SavedCollectionComparison(val time: Instant, val digest: String, val items: Map<String, String>) {
    init {
        require(items.size in 1..PublicShareManifest.MAX_ENTRIES)
        val checksum = Regex("[0-9a-f]{64}")
        require(checksum.matches(digest) && items.all { checksum.matches(it.key) && checksum.matches(it.value) })
    }

    override fun toString() = "Private collection comparison"
    fun encode() = listOf("1", time.toString(), digest, items.entries.joinToString("\n") { "${it.key}|${it.value}" })
        .joinToString("\n").encodeToByteArray()

    fun differences(next: SavedCollectionComparison): String {
        val keys = next.items.keys.toList()
        val added = keys.indices.filter { keys[it] !in items }.map { it + 1 }
        val revised = keys.indices.filter { keys[it] in items && items[keys[it]] != next.items[keys[it]] }.map { it + 1 }
        return buildString {
            appendLine(if (digest == next.digest) "Identical collection bytes" else "Collection bytes differ")
            appendLine("New identities · ${added.size}" + if (added.isEmpty()) "" else " · items ${added.joinToString()}")
            appendLine("Revised title or description · ${revised.size}" + if (revised.isEmpty()) "" else " · items ${revised.joinToString()}")
            append("No longer listed · ${items.keys.count { it !in next.items }}")
        }
    }

    companion object {
        // Headers plus one line of two 64-byte digests and a separator per entry.
        private const val MAX_RECORD_BYTES = 2 + 40 + 1 + 64 + 130 * PublicShareManifest.MAX_ENTRIES
        fun capture(rows: PublicShareManifest.CollectionPreview, now: Instant): SavedCollectionComparison {
            val items = rows.associate { item ->
                sha256(item.magnet.encodeToByteArray()) to
                    sha256("${item.title.length}:${item.title}${item.description}".encodeToByteArray())
            }
            require(items.size == rows.size)
            return SavedCollectionComparison(now, rows.digest, items)
        }

        private fun storage(dir: File) = AtomicFile(File(dir, "shared-collection-comparison"))
        @Synchronized fun read(dir: File): SavedCollectionComparison? {
            val file = storage(dir)
            if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return null
            val bytes = file.readBoundedRecord(MAX_RECORD_BYTES)
            val lines = bytes.decodeToString().split('\n')
            require(lines.first() == "1")
            val result = SavedCollectionComparison(Instant.parse(lines[1]), lines[2], lines.drop(3).associate {
                it.substringBefore('|') to it.substringAfter('|')
            })
            require(result.encode().contentEquals(bytes))
            return result
        }

        @Synchronized fun replace(dir: File, expected: SavedCollectionComparison?, next: SavedCollectionComparison?,
                                  current: () -> Boolean): Boolean {
            if (!current() || read(dir) != expected || !current()) return false
            val file = storage(dir)
            if (next == null) file.delete()
            else file.writeDurableRecord(beforeCommit = { check(current()) }) { it.write(next.encode()) }
            return read(dir) == next
        }
    }
}

@Composable
internal fun CollectionComparisonPanel(entries: PublicShareManifest.CollectionPreview?, accepted: Boolean,
                                     current: () -> Boolean) {
    val dir = LocalContext.current.applicationContext.noBackupFilesDir
    val epoch = TransferPrivacyRuntime.lifecycleRevision
    var expanded by remember(entries, epoch, accepted) { mutableStateOf(false) }
    OutlinedButton({ if (current()) expanded = !expanded }) {
        Text(if (expanded) "Close saved comparison" else "Compare across restarts…")
    }
    if (!expanded) return
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf<SavedCollectionComparison?>(null) }
    var busy by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    val authorized by rememberUpdatedState(current)
    val approved by rememberUpdatedState(accepted)
    fun active() = expanded && epoch == TransferPrivacyRuntime.lifecycleRevision && authorized()
    LaunchedEffect(Unit) {
        try {
            val old = withContext(Dispatchers.IO) { SavedCollectionComparison.read(dir) }
            if (active()) saved = old
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { failed = true }
        finally { busy = false }
    }
    if (failed) { Text("Could not confirm the saved comparison. Close and check again."); return }
    if (busy) { Text("Checking comparison…"); return }
    val before = saved
    val sample = remember(entries, accepted) {
        entries?.takeIf { accepted }?.let { SavedCollectionComparison.capture(it, Instant.now()) }
    }
    fun change(next: SavedCollectionComparison?) {
        if (busy || !active() || (next != null && !approved)) return
        busy = true
        scope.launch {
            try {
                val success = withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    SavedCollectionComparison.replace(dir, before, next) {
                        job.isActive && active() && (next == null || approved)
                    }
                }
                if (active() && success) saved = next else failed = true
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { failed = true }
            finally { busy = false }
        }
    }
    Text("Keep one comparison on this device until replaced or forgotten. It stores the time and checksums of the collection, torrent identities and text. Anyone with the same content could match them. No automatic checks.")
    if (before != null) {
        Text("Saved ${before.items.size} entries · ${before.time} · ${before.digest}")
        if (sample != null) {
            Text(before.differences(sample))
            Text("Numbers refer to the current collection. Dates and order can change the overall checksum. Check that both exports came from the same publisher.")
        }
        OutlinedButton({ change(null) }) { Text("Forget saved comparison") }
    } else Text("No comparison saved.")
    if (sample != null && sample.digest != before?.digest) {
        OutlinedButton({ change(sample.copy(time = Instant.now())) }) {
            Text(if (before == null) "Save these checksums" else "Replace saved checksums with this collection")
        }
    }
}
