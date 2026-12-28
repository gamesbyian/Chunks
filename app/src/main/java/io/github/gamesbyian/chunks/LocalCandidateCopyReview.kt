package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalFolderHistory
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class CopyFolder(val root: java.io.File, val identity: LocalExclusiveRename.Folder)

private fun copyFolder(app: android.content.Context, owner: LocalFolderOwner): CopyFolder? {
    return try {
        val root = LocalDownloadPlaces.appDownloads(app) ?: return null
        val source = java.io.File(owner.place).canonicalFile.toPath()
        if (root.canonicalFile != root || root.toPath().startsWith(source) || source.startsWith(root.toPath()) ||
            LocalPlaceWriteProbe.verify(root) != null) return null
        CopyFolder(root, LocalExclusiveRename.folder(root.toPath()) ?: return null)
    } catch (_: java.io.IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}

private class CandidateProgress(val total: Long) {
    var copied by mutableStateOf(0L)
    var cancel by mutableStateOf(false)
}

private val active = mutableStateMapOf<LocalFolderOwner, CandidateProgress>()

@Composable
internal fun LocalCandidateCopyProgress(row: UnifiedTransferObservation) {
    val owner = LocalFolderOwner(row.key.identity, row.localRegistration ?: return, row.reportedSaveFolder ?: return)
    val state = active[owner] ?: return
    Text(when {
        state.cancel -> "Stopping independent copy…"
        state.copied == 0L -> "Checking the source again…"
        state.copied == state.total -> "Checking the independent copy…"
        else -> "Copied ${state.copied} of ${state.total} bytes"
    })
    OutlinedButton(onClick = { state.cancel = true }, enabled = !state.cancel,
        modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel independent copy") }
}

@Composable
internal fun LocalCandidateCopyReview(ticket: LocalCrossSeedComparison.VerificationTicket, gate: DetailCopyOwner) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val engine = LocalEngineHolder.current() ?: return
    val owner = ticket.source.owner()
    val sourceKey = io.github.gamesbyian.chunks.model.UnifiedTransferKey.verified(
        io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL, owner.identity)
    var place by remember(ticket, engine) { mutableStateOf<CopyFolder?>(null) }
    var message by remember(ticket, engine) { mutableStateOf("") }
    val touch = Modifier.heightIn(min = 48.dp)
    if (message.isNotEmpty()) Text(message)
    val selected = place
    if (selected == null) {
        OutlinedButton(modifier = touch, onClick = {
            if (!gate.current()) return@OutlinedButton
            scope.launch {
                val choice = withContext(Dispatchers.IO) {
                    copyFolder(app, owner)
                }
                if (gate.current()) {
                    place = choice
                    message = if (choice == null) "A separate Chunks app folder is unavailable." else ""
                }
            }
        }) { Text("Review an independent copy") }
        return
    }
    val size = ticket.members.filterNot { it.padding }.sumOf { it.sizeBytes }
    val target = ticket.candidateIdentity
    val renamed = LocalCandidateCopy.renamed(ticket)
    Text("Copy $size bytes from ${owner.place} to the Chunks app folder at ${selected.root.path}. " +
        (if (ticket.recut != null) "The bytes are split or joined into the candidate's ${ticket.candidateMembers.count { !it.padding }} files, as reviewed above,"
        else if (renamed == null) "The new files use the candidate’s declared paths"
        else "The new files use the candidate's ${renamed.size} file names, matched by the verification above,") +
        " and are removed on uninstall. Existing files will never be replaced.")
    Text("Candidate " + listOfNotNull(target.v1, target.v2).joinToString(" / "))
    Text("The original stays stopped in its current folder. This only copies files. " +
        "Once the copy is verified, you can add it here as a second transfer.")
    ResponsiveActionGroup(maxColumns = 2) { cell ->
        OutlinedButton(modifier = cell, onClick = {
            if (!gate.current() || engine !== LocalEngineHolder.current()) return@OutlinedButton
            val state = CandidateProgress(size)
            if (!LocalDetailsRuns.run(sourceKey.infoHash, sourceKey.storedIdentity()) {
                    active[owner] = state
                    try {
                        if (copyFolder(app, owner) != selected)
                            return@run "The Chunks app folder changed. No copy made."
                        LocalCandidateCopy.run(engine, ticket, selected.root, LocalFolderHistory(app.noBackupFilesDir),
                            { state.cancel || engine !== LocalEngineHolder.current() ||
                                LocalExclusiveRename.folder(selected.root.toPath()) != selected.identity },
                            { state.copied = it }).also { result ->
                                val definition = ticket.definition
                                if (result == LocalFolderHistory.CandidateResult.VERIFIED && definition != null)
                                    LocalCandidateSeed.ready[owner] =
                                        LocalCandidateSeed.Copy(definition.copyOf(), ticket.candidateIdentity, selected.root)
                            }.message
                    } finally { active.remove(owner) }
                }) message = LocalDetailsRuns.LOCKED
        }) { Text("Copy files here and verify") }
        OutlinedButton(modifier = cell, onClick = { place = null }) { Text("Close copy review") }
    }
}
