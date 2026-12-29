package io.github.gamesbyian.chunks

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.rpc.ClientFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Short-lived reported metadata, owned by the current authorized Transfers view. */
internal class TransferFileInventory {
    private data class Entry(val owner: Any?, val at: Long, val files: List<ClientFile>?)
    private val entries = linkedMapOf<UnifiedTransferKey, Entry>()
    private val reads = Mutex()
    private var storedPaths = 0

    fun wrap(target: SelectedFileSearch.Target, owner: Any?): SelectedFileSearch.Target {
        val read = target.read ?: return target
        return target.copy(read = {
            reads.withLock {
                if (!target.authorized()) throw java.io.IOException("File list changed")
                val now = SystemClock.elapsedRealtime()
                val entry = entries[target.key]
                if (entry?.owner == owner && entry != null && now - entry.at in 0 until 120_000L) {
                    entry.files ?: throw java.io.IOException("File inventory unavailable")
                } else {
                    val files = try { read() }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (limited: io.github.gamesbyian.chunks.rpc.FileSearchLimitReached) { throw limited }
                    catch (_: Exception) { null }
                    if (!target.authorized()) throw java.io.IOException("File list changed")
                    val size = files?.sumOf { it.path.length.toLong() } ?: 0
                    if (size <= SelectedFileSearch.MAX_PATH_CHARS_TOTAL) {
                        entries.remove(target.key)?.let { storedPaths -= it.files?.sumOf { file -> file.path.length } ?: 0 }
                        while (entries.size >= 100 || storedPaths + size > SelectedFileSearch.MAX_PATH_CHARS_TOTAL) {
                            val oldest = entries.remove(entries.keys.first())
                            storedPaths -= oldest?.files?.sumOf { it.path.length } ?: 0
                        }
                        entries[target.key] = Entry(owner, now, files)
                        storedPaths += size.toInt()
                    }
                    files ?: throw java.io.IOException("File inventory unavailable")
                }
            }
        })
    }
}

@Composable
internal fun UnifiedFileResults(
    rawQuery: String, targets: List<SelectedFileSearch.Target>, witness: Any, inventory: TransferFileInventory,
    unavailableClients: Boolean, viewCurrent: () -> Boolean, onOpen: (UnifiedTransferKey) -> Unit,
    actions: @Composable (SelectedFileSearch.Match, SelectedFileSearch.Target) -> Unit
) {
    if (rawQuery.isBlank()) {
        Text("Search reported file names or paths on included clients.")
        return
    }
    val available by rememberUpdatedState(targets)
    val current by rememberUpdatedState(viewCurrent)
    var includeDefinitions by remember(rawQuery, witness) { mutableStateOf(false) }
    var group by remember(rawQuery) { mutableIntStateOf(0) }
    var page by remember(rawQuery, group) { mutableIntStateOf(0) }
    var cancelled by remember(rawQuery, group) { mutableStateOf(false) }
    var running by remember(rawQuery, witness, group, includeDefinitions) { mutableStateOf(false) }
    var consulted by remember(rawQuery, witness, group, includeDefinitions) { mutableIntStateOf(0) }
    var covered by remember(rawQuery, witness, group, includeDefinitions) { mutableIntStateOf(0) }
    var matches by remember(rawQuery, witness, group, includeDefinitions) { mutableStateOf(emptyList<SelectedFileSearch.Match>()) }
    var limited by remember(rawQuery, witness, group, includeDefinitions) { mutableStateOf(false) }
    val pageSize = SelectedFileSearch.PAGE_SIZE
    val groupSize = SelectedFileSearch.MAX_TRANSFERS
    val from = group * groupSize
    val size = minOf(groupSize, (targets.size - from).coerceAtLeast(0))
    LaunchedEffect(rawQuery, witness, group, cancelled, includeDefinitions) {
        if (cancelled || size == 0) return@LaunchedEffect
        running = true
        consulted = 0
        covered = 0
        matches = emptyList()
        limited = false
        try {
            delay(350)
            var examined = 0
            var characters = 0
            for (target in available.drop(from).take(groupSize)) {
                if (!current()) return@LaunchedEffect
                if (examined >= SelectedFileSearch.MAX_FILES_TOTAL || characters >= SelectedFileSearch.MAX_PATH_CHARS_TOTAL) {
                    limited = true
                    break
                }
                val observed = SelectedFileSearch.scan(rawQuery, listOf(inventory.wrap(target, witness)),
                    viewCurrent = current, includeDefinitions = includeDefinitions)
                if (observed !is SelectedFileSearch.Outcome.Observed) {
                    if (observed == SelectedFileSearch.Outcome.Revoked) matches = emptyList()
                    break
                }
                consulted++
                val source = observed.result.sources.single()
                if (source.coverage == SelectedFileSearch.Coverage.OBSERVED) covered++
                examined += source.examined
                val keep = observed.result.matches.takeWhile { match ->
                    characters += match.path.length
                    characters <= SelectedFileSearch.MAX_PATH_CHARS_TOTAL
                }
                if (keep.size < observed.result.matches.size) limited = true
                matches = matches + keep
            }
        } finally {
            running = false
        }
    }

    if (!current()) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val coverage = when {
            running -> "Checking $consulted of $size transfers…"
            cancelled -> "Search paused"
            size == 0 -> "No transfers available to search"
            else -> "${matches.size} matches · $covered of $size inventories read"
        }
        Text(coverage, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (unavailableClients || !running && (covered < size || limited))
            Text("Some file inventories are unavailable or exceeded search limits.", style = MaterialTheme.typography.bodySmall)
        if (targets.drop(from).take(groupSize).any { it.requiresDefinition && it.read != null }) {
            TextButton({ includeDefinitions = !includeDefinitions; page = 0 }) {
                Text(if (includeDefinitions) "Exclude private qBittorrent definitions"
                    else "Include private qBittorrent definitions for this search")
            }
        }
        if (running || cancelled) TextButton({ cancelled = !cancelled }) { Text(if (cancelled) "Continue search" else "Cancel search") }
        val owners = targets.associateBy { it.key }
        matches.drop(page * pageSize).take(pageSize).forEach { match ->
            val target = owners[match.key]?.takeIf { it.authorized() } ?: return@forEach
            key(match.key, match.index, match.path, match.sizeBytes) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(match.path.substringAfterLast('/').substringAfterLast('\\'), style = MaterialTheme.typography.bodyLarge)
                        val folder = match.path.substringBeforeLast('/', "")
                        if (folder.isNotEmpty()) Text(folder, style = MaterialTheme.typography.bodySmall)
                        Text("${Units.bytes(match.sizeBytes)} · ${match.clientLabel}", style = MaterialTheme.typography.bodySmall)
                        TextButton({ if (target.authorized()) onOpen(match.key) }) { Text(match.transferName) }
                    }
                    actions(match, target)
                }
            }
        }
        if (matches.size > pageSize) ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton({ page-- }, modifier = place, enabled = page > 0) { Text("Previous results") }
            OutlinedButton({ page++ }, modifier = place, enabled = (page + 1) * pageSize < matches.size) { Text("Next results") }
        }
        if (!running && (from > 0 || from + size < targets.size)) ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton({ group-- }, modifier = place, enabled = group > 0) { Text("Previous transfers") }
            OutlinedButton({ group++ }, modifier = place, enabled = from + size < targets.size) { Text("Search more transfers") }
        }
    }
}
