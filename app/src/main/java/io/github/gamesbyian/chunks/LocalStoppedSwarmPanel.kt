package io.github.gamesbyian.chunks

import android.content.SharedPreferences
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ENABLED = "review-stopped-pieces"
@Composable
private fun swarmPreferences(): SharedPreferences? {
    val app = LocalContext.current.applicationContext
    var loaded by remember(app) { mutableStateOf<SharedPreferences?>(null) }
    LaunchedEffect(app) {
        loaded = withContext(Dispatchers.IO) {
            try {
                app.getSharedPreferences("local-swarm-review", android.content.Context.MODE_PRIVATE)
                    .also { it.getBoolean(ENABLED, false) }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
              catch (_: Exception) { null }
        }
    }
    return loaded
}

@Composable
internal fun LocalStoppedSwarmOption(modifier: Modifier = Modifier) {
    Text("Stopped swarm comparison", modifier)
    val prefs = swarmPreferences() ?: return
    var enabled by remember { mutableStateOf(prefs.getBoolean(ENABLED, false)) }
    Text("Find compatible public transfers on this device. Search stopped jobs or enter the full hash of a running source. A complete seed can keep running. Stop incomplete jobs separately before comparing both files. Each file check and copy needs approval.")
    OutlinedButton(onClick = {
        enabled = !enabled
        prefs.edit().putBoolean(ENABLED, enabled).apply()
    }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (enabled) "Turn off stopped swarm comparison" else "Allow stopped swarm comparison")
    }
}

// Stop makes the inventory stale and temporarily revokes the copy owner. Keep just
// the hint across that gap. The registration token includes the engine session UUID.
@Composable
internal fun rememberSwarmSource(row: UnifiedTransferObservation?) =
    remember(row?.key, row?.localRegistration, row?.reportedSaveFolder) {
        mutableStateOf<LocalStoppedSwarmReview.Job?>(null)
    }

@Composable
internal fun LocalStoppedSwarmPanel(observation: UnifiedTransferObservation, owner: DetailCopyOwner,
                                     handoff: androidx.compose.runtime.MutableState<LocalStoppedSwarmReview.Job?>) {
    val app = LocalContext.current.applicationContext
    val prefs = swarmPreferences() ?: return
    if (!prefs.getBoolean(ENABLED, false) || observation.key.environment != EnvironmentSnapshots.LOCAL ||
        observation.started == null || observation.localRegistration.isNullOrBlank()) return
    val engine = LocalEngineHolder.current() ?: return
    val allowed by rememberUpdatedState(owner.current)
    if (observation.started == true || (observation.sizeBytes ?: 0) > io.github.gamesbyian.chunks.engine.StoppedPieceComparison.SEARCH_LIMIT) {
        if (observation.hasError || observation.localQueueWait != null || observation.metadataPending == true || observation.localIdentityUnresolved ||
            observation.progressPpm == 1_000_000 || observation.checkingExistingData == true) return
        key(observation.key, observation.localRegistration, observation.reportedSaveFolder, engine, owner.generation) {
            val receipt = mergeReceipt(observation.key, observation.localRegistration)
            val canStop = observation.started == true && (observation.sizeBytes ?: 0L) in
                1L..io.github.gamesbyian.chunks.engine.StoppedPieceComparison.SEARCH_LIMIT
            MetadataSourceSearch(observation, engine, stop = if (!canStop) null else { matches ->
                if (allowed() && prefs.getBoolean(ENABLED, false)) {
                    handoff.value = null
                    LocalDetailsRuns.run(receipt) {
                        val result = engine.stopForSwarmReview(observation, matches) {
                            allowed() && engine === LocalEngineHolder.current() && prefs.getBoolean(ENABLED, false)
                        }
                        if (result == LocalSwarmHandoff.READY && matches.first().stopEvidence?.member == null) handoff.value = matches.singleOrNull()?.source
                        result.message
                    }
                }
            }) {
                allowed() && engine === LocalEngineHolder.current() && prefs.getBoolean(ENABLED, false)
            }
        }
        return
    }
    key(observation.key, observation.localRegistration, observation.reportedSaveFolder, engine, owner.generation) {
        var expanded by remember { mutableStateOf(false) }
        var id by remember { mutableStateOf("") }
        var suggestions by remember { mutableStateOf<List<LocalStoppedSwarmReview.Suggestion>>(emptyList()) }
        var selectedHint by remember { mutableStateOf<LocalStoppedSwarmReview.Job?>(null) }
        var pair by remember { mutableStateOf<Pair<LocalStoppedSwarmReview.Job, LocalStoppedSwarmReview.Job>?>(null) }
        var choices by remember { mutableStateOf<List<LocalStoppedSwarmReview.Job>>(emptyList()) }
        var approval by remember { mutableStateOf<LocalStoppedSwarmReview.Review?>(null) }
        var root by remember { mutableStateOf<java.io.File?>(null) }
        val operation = remember(approval) { LocalStoppedReconstruction.newId() }
        var work by remember { mutableStateOf<Job?>(null) }
        var message by remember { mutableStateOf("") }
        val scope = rememberCoroutineScope()
        val touch = Modifier.heightIn(min = 48.dp)
        fun current() = allowed() && engine === LocalEngineHolder.current() && prefs.getBoolean(ENABLED, false)
        fun reviewPair(input: String, expected: LocalStoppedSwarmReview.Job?) {
            if (!current() || work != null) return
            selectedHint = expected
            id = if (expected == null) input else ""
            suggestions = emptyList()
            val hash = input.lowercase(java.util.Locale.ROOT)
            pair = null
            choices = emptyList()
            approval = null
            message = "Checking registrations…"
            work = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val found = withContext(Dispatchers.IO) {
                        LocalStoppedSwarmReview.comparisonPair(engine, observation, hash, expected)
                    }
                    if (current()) {
                        if (found != null) id = input
                        choices = found?.first.orEmpty()
                        pair = found?.let { (expected ?: it.first.first()) to it.second }
                        message = if (found == null) "Check both IDs and sizes. Stop the destination and any incomplete source, then refresh Transfers." else ""
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    if (current()) message = "Could not confirm both registrations and source files."
                } finally { work = null }
            }
            work?.start()
        }
        handoff.value?.let { donor ->
            // Never display cached donor details. Resolve the exact pair on demand.
            OutlinedButton(modifier = touch, enabled = work == null, onClick = {
                if (current() && work == null) {
                    handoff.value = null
                    expanded = true
                    reviewPair(donor.key.storedIdentity(), donor)
                }
            }) { Text("Review stopped destination and selected source") }
        }
        OutlinedButton(modifier = touch, enabled = work == null, onClick = {
            handoff.value = null
            expanded = !expanded
            suggestions = emptyList()
            selectedHint = null
            pair = null
            choices = emptyList()
            approval = null
            message = ""
            id = ""
        }) { Text(if (expanded) "Close stopped swarm comparison" else "Compare stopped swarms") }
        if (expanded) {
            if (work == null) MetadataSourceSearch(observation, engine, choose = {
                reviewPair(it.key.storedIdentity(), it)
            }, chooseGroup = { sources ->
                if (current() && work == null) {
                    pair = null
                    choices = emptyList()
                    suggestions = emptyList()
                    approval = null
                    selectedHint = null
                    id = ""
                    message = "Checking all selected sources and the destination…"
                    work = scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                val task = currentCoroutineContext()
                                val target = engine.status(observation.key.identity.legacyLocator())
                                    ?.takeIf(observation::matchesLocalLifecycle)?.let(LocalStoppedSwarmReview::job)
                                target?.let {
                                    LocalStoppedSwarmReview.reviewSources(engine, sources, it, { task.isActive && current() }) {}
                                }
                            }
                            root = withContext(Dispatchers.IO) { app.noBackupFilesDir.canonicalFile }
                            if (current()) {
                                approval = result
                                message = if (result == null) "Could not confirm a safe recovery. Check the sources and destination again."
                                    else "Verified ${result.evidence.compatible} missing bytes across the selected files. No bytes copied yet."
                            }
                        } finally { work = null }
                    }
                    work?.start()
                }
            }, current = ::current)
            Text("Choose a stopped source or enter the full hash of a complete Local seed up to 64 GiB total. A running seed stays active. Both jobs must be public. The chosen source file and destination can each be up to 64 GiB, with at most 8,192 destination pieces. The destination can be a single file that has not started yet. Either file may be shorter than declared. Only whole verified pieces on disk count. If it has no verified pieces, the source must prove every destination piece. For a source up to 64 GiB with up to 32 wanted files, choose one file with verified pieces. A v1 file cannot share a piece with its neighbours. The source may be complete. Whole pieces can also match a different position on the destination piece grid. A short final piece must match at the same offset. File names alone cannot prove a match.")
            Text("Search up to 32 other stopped Local jobs with downloaded data. Suggestions show up to 32 matching files from public sources using declared hashes and native piece records. No payload is read. Enter a full hash, a paired Local identity or paste a magnet. Only the hashes are kept for this search. No peers or trackers are contacted.")
            OutlinedButton(modifier = touch, enabled = work == null, onClick = {
                if (!current() || work != null) return@OutlinedButton
                pair = null
                approval = null
                choices = emptyList()
                suggestions = emptyList()
                selectedHint = null
                id = ""
                message = "Looking for matching piece hashes…"
                work = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val found = withContext(Dispatchers.IO) {
                            val task = currentCoroutineContext()
                            val target = engine.status(observation.key.identity.legacyLocator())
                                ?.let(LocalStoppedSwarmReview::job)
                            if (target == null || target.key != observation.key ||
                                target.token != observation.localRegistration || target.place != observation.reportedSaveFolder) null
                            else LocalStoppedSwarmReview.suggestions(engine, target) { task.isActive && current() }
                        }
                        if (current() && isActive) {
                            suggestions = found.orEmpty()
                            message = when {
                                found == null -> "Could not confirm this public stopped destination. Refresh Transfers."
                                found.isEmpty() -> "No matching sources found in this search. Other piece sizes may still work by full hash."
                                else -> "Choose a suggested source, then review both jobs. Matching hashes do not prove the files on disk."
                            }
                        }
                    } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                      catch (_: Exception) { if (current()) message = "Source search unavailable." }
                    finally { work = null }
                }
                work?.start()
            }) { Text("Find stopped sources") }
            if (suggestions.isNotEmpty()) Text("Distinct possible bytes across these files · ${suggestions.sumOf { it.additional }}. Review one source at a time.")
            for (hint in suggestions) {
                val source = hint.source
                OutlinedButton(modifier = touch, enabled = work == null, onClick = {
                    if (!current()) return@OutlinedButton
                    selectedHint = source
                    id = source.key.storedIdentity()
                    suggestions = emptyList()
                    message = "Source selected. Review both jobs before comparing files."
                }) { Text("${source.member?.path ?: source.name} · ${hint.summary()}\n${source.key.storedIdentity()}\n${source.place}") }
            }
            OutlinedTextField(value = id, label = { Text("Source full v1 or v2 info hash") }, singleLine = true,
                enabled = work == null, onValueChange = {
                    selectedHint = null
                    suggestions = emptyList()
                    val parsed = LocalStoppedSwarmReview.sourceInput(it)
                    id = parsed.orEmpty()
                    pair = null
                    choices = emptyList()
                    approval = null
                    message = if (parsed == null) "Enter a valid full hash or paste a complete magnet." else ""
                })
            OutlinedButton(modifier = touch, enabled = work == null && LocalStoppedSwarmReview.sourceTopics(id) != null,
                onClick = {
                    reviewPair(id, selectedHint)
                }) { Text("Review both jobs") }
            pair?.let { (source, target) ->
                if (source.seeding) Text("This source is seeding. Chunks will flush and verify its file without stopping it.")
                Text("Source · ${source.name}\n${source.key.storedIdentity()}\n${source.place}")
                Text("Destination · ${target.name}\n${target.key.storedIdentity()}\n${target.place}")
                source.member?.let { selected ->
                    Text("Selected source file · ${selected.path}")
                    if (choices.size > 1) {
                        Text("Choose one file. Each comparison reads only that member and the destination.")
                        for (option in choices) {
                            val file = option.member ?: continue
                            OutlinedButton(modifier = touch, enabled = work == null && option != source, onClick = {
                                approval = null
                                message = ""
                                pair = option to target
                            }) { Text("${file.path} · ${file.doneBytes} of ${file.sizeBytes} bytes verified") }
                        }
                    }
                }
                Text("Declared sizes · source ${source.readSize} bytes, destination ${target.size} bytes.")
                Text("Two reads of each file · up to ${(source.readSize + target.size) * 2} bytes total. Nothing will be copied, started or announced.")
                OutlinedButton(modifier = touch, enabled = work == null, onClick = {
                    if (work != null || !current()) return@OutlinedButton
                    approval = null
                    message = "Checking pieces…"
                    work = scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                val context = currentCoroutineContext()
                                LocalStoppedSwarmReview.review(engine, source, target, { context.isActive && current() }) {
                                    if (context.isActive) message = "Read $it bytes"
                                }
                            }
                            root = withContext(Dispatchers.IO) { app.noBackupFilesDir.canonicalFile }
                            if (current()) approval = result?.takeIf { it.recoverable }
                            if (current()) message = if (result == null)
                                "No reliable comparison. Check for private jobs, shared or incomplete files, changed registrations, stale piece data or a destination of more than 8,192 pieces."
                            else if (result.evidence.present == 0L && !result.recoverable)
                                "The destination has no verified pieces. The source cannot supply the whole file. No bytes recovered."
                            else "At this check, ${result.evidence.present} destination bytes were verified and ${result.evidence.missing} were missing. " +
                                "${result.evidence.pieces.size} whole missing pieces matched the source. Up to ${result.evidence.compatible} bytes can be recovered. No bytes recovered."
                        } finally { work = null }
                    }
                    work?.start()
                }) { Text("Check compatible pieces") }
            }
            val approved = approval
            val storage = root
            if (approved != null && storage != null && work == null) {
                val target = approved.b.job
                val folder = LocalStoppedReconstruction.destination(storage, operation)
                if (approved.donors.size > 1) {
                    Text("Recover ${approved.evidence.compatible} bytes from these verified files")
                    if (approved.a.job.seeding) Text("The source will continue seeding during recovery.")
                    for (donor in approved.donors) {
                        val job = donor.sample.job
                        Text("${donor.sample.file.path} · ${job.key.storedIdentity()}\n${job.place}")
                    }
                    Text("Destination · ${target.name}\n${target.key.storedIdentity()}\n${target.place}")
                }
                if (approved.b.absent) Text("The destination file is absent. Its original folder will stay untouched. If a file appears there, check again.")
                if (approved.evidence.shiftedOffsets.isNotEmpty()) {
                    Text("Pieces matched at a different position: ${approved.evidence.shiftedOffsets.size}. " +
                        "Each will be checked against the destination at its new position.")
                }
                if (!approved.completeTarget) {
                    Text("Partial recovery · ${approved.evidence.compatible} bytes matched. " +
                        "${approved.remaining} bytes will still need downloading. " +
                        "Unverified ranges in the new file will be filled with zeros.")
                }
                Text("An independent copy needs ${target.size} bytes in ${folder.path}. This private folder is removed on uninstall. " +
                    "Existing originals stay where they are. Only the stopped destination will switch to the new folder and recheck every piece.")
                OutlinedButton(modifier = touch, onClick = {
                    if (!current() || approval !== approved) return@OutlinedButton
                    approval = null
                    val state = MergeProgress()
                    val receipt = mergeReceipt(target.key, target.token)
                    if (!LocalDetailsRuns.run(receipt) {
                            activeMerges[receipt] = state
                            try {
                                LocalStoppedReconstruction.run(engine, approved, storage, operation, {
                                    state.cancelled() || engine !== LocalEngineHolder.current() || !prefs.getBoolean(ENABLED, false)
                                }, { state.switching = true }) { state.read = it }.message
                            } finally {
                                activeMerges.remove(receipt)
                                // Existing file lists observe the client locator for invalidation only.
                                val revisions = LocalDetailsRuns.revisions
                                val locator = target.key.infoHash
                                revisions[locator] = (revisions[locator] ?: 0) + 1
                            }
                        }) message = LocalDetailsRuns.LOCKED
                }) { Text(if (approved.completeTarget) "Create verified copy and switch destination"
                    else "Recover matched pieces and switch destination") }
            }
            if (work != null) OutlinedButton(modifier = touch, onClick = {
                work?.cancel()
                message = "Comparison cancelled. Nothing was changed."
            }) { Text("Cancel comparison") }
            if (message.isNotBlank()) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

private class MergeProgress(val importCount: Int? = null) {
    var dispatched by mutableStateOf(0)
    var read by mutableStateOf(0L)
    var switching by mutableStateOf(false)
    var pause by mutableStateOf(false)
    var cancel by mutableStateOf(false)
    fun cancelled(): Boolean {
        val deadline = System.nanoTime() + 30_000_000_000L
        while (pause && !cancel && !switching && System.nanoTime() < deadline) Thread.sleep(100)
        return cancel || pause && !switching
    }
}

private fun mergeReceipt(key: UnifiedTransferKey, token: String) = "local-merge:${key.storedIdentity()}:$token"
private val activeMerges = mutableStateMapOf<String, MergeProgress>()

@Composable
internal fun LocalMergeStatus(observation: UnifiedTransferObservation, access: DetailCopyOwner?) {
    val token = observation.localRegistration ?: return
    val receipt = mergeReceipt(observation.key, token)
    val app = LocalContext.current.applicationContext
    val run = activeMerges[receipt]
    KeepScreenOnWhile(run != null)
    DisposableEffect(receipt) {
        onDispose {
            if (LocalDetailsRuns.running[receipt] != true) {
                LocalDetailsRuns.outcomes.remove(receipt)
                LocalDetailsRuns.revisions.remove(receipt)
            }
        }
    }
    LocalDetailsRuns.outcomes[receipt]?.let { result ->
        Text(result, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    val touch = Modifier.heightIn(min = 48.dp)
    if (run != null) {
        if (run.importCount != null) {
            Text("Native import · ${run.dispatched} of ${run.importCount} pieces released for writing. " +
                "Pause or cancel takes effect before the next piece. A 30-second pause cancels the remainder.")
            if (run.cancel) Text("Cancellation requested. Waiting for any submitted piece to finish.")
        } else Text(if (run.switching) "Checking the folder switch and verified pieces…"
            else "Preparing independent copy · ${run.read} bytes read. A pause cancels after 30 seconds.")
        if (!run.switching && !run.cancel && (run.importCount == null || run.dispatched < run.importCount)) {
            ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton(modifier = place, onClick = { run.pause = !run.pause }) {
                    Text(if (run.pause) "Continue merge" else "Pause merge")
                }
                OutlinedButton(modifier = place, onClick = { run.cancel = true }) { Text("Cancel merge") }
            }
        }
        return
    }
    val engine = LocalEngineHolder.current() ?: return
    val place = observation.reportedSaveFolder ?: return
    key(engine, receipt, place, observation.started, LocalDetailsRuns.revisions[receipt]) {
        var history by remember { mutableStateOf(emptyList<String>()) }
        var pending by remember { mutableStateOf<LocalStoppedReconstruction.Interrupted?>(null) }
        var mapped by remember { mutableStateOf<LocalMemberRecovery.Interrupted?>(null) }
        LaunchedEffect(Unit) {
            var candidate: LocalStoppedReconstruction.Interrupted? = null
            var member: LocalMemberRecovery.Interrupted? = null
            history = withContext(Dispatchers.IO) {
                try {
                    LocalStoppedReconstruction.history(app.noBackupFilesDir.canonicalFile, engine,
                        observation.key.identity, token, place, { !isActive }) { candidate = it } +
                        LocalMemberRecovery.history(app.noBackupFilesDir.canonicalFile, engine, observation) { member = it }
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { listOf("Stopped merge history could not be confirmed. No retry occurred.") }
            }
            pending = candidate
            mapped = member
        }
        if (access != null) {
            ActiveImportReceipt(engine, observation, access)
        }
        history.forEach { Text(it) }
        val interrupted = mapped
        if (interrupted != null && observation.started == false && access != null && run == null) {
            Text("Recheck the whole stopped transfer and save its current pieces for ${interrupted.file.path}. No files will be copied or switched. Recovered bytes will remain unknown.")
            OutlinedButton(onClick = {
                fun current() = access.current() && engine === LocalEngineHolder.current()
                if (current()) LocalDetailsRuns.run(receipt) {
                    if (LocalMemberRecovery.checkpoint(app.noBackupFilesDir.canonicalFile, engine, observation, interrupted, ::current))
                        "Verified and saved the current stopped layout."
                    else "Could not confirm the current layout. Refresh Details before another check."
                }
            }, modifier = touch) { Text("Recheck and save current layout") }
        }
        val reviewed = pending
        if (reviewed != null && observation.started == false && access != null && run == null) {
            if (reviewed.originalFolder) Text("Verify the original file in ${reviewed.place} and keep this folder. " +
                "The independent copy stays separate. The switch will not be repeated.")
            Text("Save the current ${reviewed.verifiedBytes} verified bytes in the stopped transfer’s resume data. " +
                "Chunks will check the pieces again. No files will be copied or switched.")
            OutlinedButton(onClick = {
                fun current() = access.current() && engine === LocalEngineHolder.current()
                if (current()) LocalDetailsRuns.run(receipt) {
                    if (LocalStoppedReconstruction.checkpoint(app.noBackupFilesDir.canonicalFile, engine, reviewed) { !current() })
                        "Saved and verified the stopped piece map. The transfer remains stopped."
                    else "Could not confirm a fresh checkpoint. Reopen Details and check the current folder."
                }
            }, modifier = touch) { Text("Verify and save stopped pieces") }
        }
    }
}

/** An explicit Stop may retain a source selection, never permission to copy. */
@Composable
private fun MetadataSourceSearch(
    observation: UnifiedTransferObservation,
    engine: io.github.gamesbyian.chunks.engine.LocalTorrentEngine,
    choose: ((LocalStoppedSwarmReview.Job) -> Unit)? = null,
    chooseGroup: ((List<LocalStoppedSwarmReview.Job>) -> Unit)? = null,
    stop: ((List<LocalStoppedSwarmReview.Suggestion>) -> Unit)? = null,
    current: () -> Boolean
) {
    var source by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    var request by remember { mutableStateOf(0) }
    var member by remember(request) { mutableStateOf<LocalTransferFile?>(null) }
    var choices by remember(request) { mutableStateOf(emptyList<LocalTransferFile>()) }
    var reading by remember(request, member) { mutableStateOf(request > 0) }
    var results by remember(request, member) { mutableStateOf<List<LocalStoppedSwarmReview.Suggestion>?>(null) }
    val allowed by rememberUpdatedState(current)
    val touch = Modifier.heightIn(min = 48.dp)
    Text("Search up to 32 stopped Local sources for matching piece hashes. For a multi-file download, choose one incomplete file with independent piece boundaries. Public jobs only, up to 64 GiB, 8,192 pieces and 32 files with all files wanted. This search reads no payload and changes no files.")
    Text("Public BEP 38 links can put a source in the search first. A shared collection or similar torrent link alone cannot establish a piece match.")
    Text("Enter a full hash or paste a magnet to check one source anywhere in the list. A complete seed selected by its full identity can stay active. An incomplete running source needs its own Stop. Files up to 64 GiB can be read for comparison. Only the hashes are kept.")
    OutlinedTextField(value = source, onValueChange = {
        val parsed = LocalStoppedSwarmReview.sourceInput(it)
        invalid = parsed == null
        source = parsed.orEmpty()
        request = 0
    }, enabled = !reading, singleLine = true, label = { Text("Limit search to one source (optional)") })
    val validInput = !invalid && (source.isEmpty() || LocalStoppedSwarmReview.sourceTopics(source) != null)
    if (!validInput) Text("Enter a complete hash or magnet, or clear the source.")
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (invalid || source.isNotEmpty()) OutlinedButton({
            request = 0
            invalid = false
            source = ""
        }, place, enabled = !reading) { Text("Clear source filter") }
        OutlinedButton({ request++ }, place, enabled = !reading && validInput) { Text("Find sources for this download") }
    }
    if (request == 0) return
    val target = member
    LaunchedEffect(request, target) {
        val found = withContext(Dispatchers.IO) {
            val task = currentCoroutineContext()
            fun valid() = task.isActive && allowed()
            try {
                val files = if (target == null) LocalStoppedSwarmReview.metadataChoices(engine, observation, ::valid)
                    ?: return@withContext null else emptyList()
                if (files.isNotEmpty()) files to null
                else files to LocalStoppedSwarmReview.metadataSuggestions(engine, observation, target, source.takeIf { it.isNotEmpty() },
                    includeUnmatched = true, current = ::valid)
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        if (allowed()) {
            if (target == null) choices = found?.first.orEmpty()
            results = found?.second
        }
        reading = false
    }
    if (choices.isNotEmpty()) {
        Text("Choose an incomplete destination file. Recover one file at a time.")
        for (file in choices) {
            OutlinedButton({ member = file }, touch, enabled = !reading && target != file) {
                Text(file.path)
            }
        }
        if (target == null) {
            OutlinedButton({ request = 0 }, touch) { Text("Dismiss source search") }
            return
        }
        Text("Matches for ${target.path}")
    }
    val matches = results
    if (!reading && matches == null && source.isNotEmpty() && (target != null || stop != null || choose != null)) {
        key(request, source, target) {
            RunningSourceStop(engine, observation, source, target, current)
        }
    }
    Text(when {
        reading -> "Checking native piece records…"
        matches == null && source.isNotEmpty() -> "No source available for byte checks. Check the hashes and transfer states."
        matches == null -> "Could not confirm an eligible file. Check file choices and refresh after the piece map settles."
        matches.isEmpty() -> "No matching source found in this search."
        matches.all { it.bytes == 0L } -> "No matching hashes. Different piece sizes or hash types can hide matching bytes. You can read the selected source file to check."
        else -> "Possible matches at the time of this check. No pieces have been copied. To recover one file of a stopped group, the selected files must cover every piece it is missing."
    }, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    matches?.firstOrNull()?.let { Text(sourceCoverage(it.coverage, false)) }
    if (observation.started == true && matches?.any { it.bytes > 0 } == true) {
        Text(if (matches.first().inProgressPieces == null) "Current block activity is unavailable."
            else "Block activity includes outstanding requests, writes and received blocks. It can change immediately. A zero count does not mean the file is safe to write.")
    }
    if (!matches.isNullOrEmpty()) key(matches, request, member) {
        // Matching still works past the piece limit; nothing that would end in a copy is offered.
        val rebuildable = matches.all { it.rebuildable }
        if (!rebuildable) Text("This file has too many pieces to copy. Chunks can rebuild up to 8,192 pieces.")
        SourceByteChecks(matches, observation, engine, target, choose.takeIf { rebuildable && target == null },
            chooseGroup.takeIf { rebuildable && target == null },
            stop.takeIf { rebuildable && (target != null || (observation.sizeBytes ?: 0L) <=
                io.github.gamesbyian.chunks.engine.StoppedPieceComparison.SEARCH_LIMIT) }, current)
    }
    OutlinedButton({ request = 0 }, touch) { Text(if (reading) "Cancel source search" else "Dismiss source search") }
}

private fun sourceCoverage(result: io.github.gamesbyian.chunks.engine.StoppedPieceComparison.Coverage,
                           checked: Boolean) = buildString {
    append(if (checked) "Source byte check" else "Possible matches from metadata")
    append(" · ${result.matched} of ${result.missing} missing bytes in this file. ")
    append("${result.missing - result.matched} bytes unmatched.")
    result.activeMatched?.let { append("\nMatching pieces with block activity span $it bytes.") }
    if (result.gapCount > 0) {
        append("\nUnmatched torrent piece indices (from 0) · ")
        append(result.gaps.joinToString { if (it.first == it.last) it.first.toString() else "${it.first}–${it.last}" })
        if (result.gapCount > result.gaps.size) append(" and ${result.gapCount - result.gaps.size} more ranges")
    }
}

@Composable
private fun SourceByteChecks(
    matches: List<LocalStoppedSwarmReview.Suggestion>,
    observation: UnifiedTransferObservation,
    engine: io.github.gamesbyian.chunks.engine.LocalTorrentEngine,
    target: LocalTransferFile?,
    choose: ((LocalStoppedSwarmReview.Job) -> Unit)?,
    chooseGroup: ((List<LocalStoppedSwarmReview.Job>) -> Unit)?,
    stop: ((List<LocalStoppedSwarmReview.Suggestion>) -> Unit)?,
    current: () -> Boolean
) {
    val touch = Modifier.heightIn(min = 48.dp)
    val allowed by rememberUpdatedState(current)
    val limit = LocalStoppedSwarmReview.MAX_BYTE_CHECKS
    val canCombine = matches.count { it.source.readSize <= io.github.gamesbyian.chunks.engine.StoppedPieceComparison.SEARCH_LIMIT } > 1
    var group by remember { mutableStateOf(emptyList<LocalStoppedSwarmReview.Job>()) }
    var checking by remember { mutableStateOf<List<LocalStoppedSwarmReview.Job>?>(null) }
    var report by remember { mutableStateOf<String?>(null) }
    var verified by remember { mutableStateOf(emptyMap<LocalStoppedSwarmReview.Job, LocalStoppedSwarmReview.Suggestion>()) }
    val selected = checking
    KeepScreenOnWhile(selected != null)
    if (selected != null) LaunchedEffect(selected) {
        val confirmed = withContext(Dispatchers.IO) {
            val task = currentCoroutineContext()
            try {
                LocalStoppedSwarmReview.metadataSuggestions(engine, observation, target, verify = selected) {
                    task.isActive && allowed()
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        if (allowed() && checking == selected) {
            verified = confirmed?.takeIf { it.size == selected.size }.orEmpty().filter { it.bytes > 0 }.associateBy { it.source }
            report = if (confirmed == null || confirmed.size != selected.size)
                "Could not complete the byte check. Refresh the search and check the selected transfers."
            else buildList {
                add(sourceCoverage(confirmed.first().coverage, true))
                for (match in confirmed) {
                    val job = match.source
                    add("${job.member?.path ?: job.name} · ${job.key.storedIdentity()}")
                    add("${match.bytes} bytes matched missing pieces · ${match.additional} beyond earlier sources")
                    match.inProgressPieces?.let { add("Matching pieces with block activity · $it") }
                }
                add("No destination data was read or written. Piece activity can change immediately.")
            }.joinToString("\n")
            checking = null
        }
    }
    report?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    val usefulGroup = report != null && selected == null && verified.size > 1 &&
        verified.values.all { it.additional > 0 } &&
        LocalStoppedSwarmReview.distinctFiles(verified.keys) &&
        verified.keys.sumOf { it.readSize } <= 2L * io.github.gamesbyian.chunks.engine.StoppedPieceComparison.SEARCH_LIMIT
    if (target != null && observation.started == false && report != null && selected == null &&
        matches.all { it.rebuildable } &&
        verified.isNotEmpty() && verified.values.all { it.additional > 0 && it.coverage.matched == it.coverage.missing } &&
        target.sizeBytes in 1L..io.github.gamesbyian.chunks.engine.StoppedPieceComparison.SEARCH_LIMIT) {
        key(verified, target) {
            StoppedMemberRecoveryPanel(engine, observation, target, verified.keys.toList(), current)
        }
    }
    val fullGroup = usefulGroup && verified.values.all { it.coverage.matched == it.coverage.missing }
    if (target != null && stop != null && report != null && selected == null && verified.isNotEmpty() &&
        target.sizeBytes in 1L..io.github.gamesbyian.chunks.engine.StoppedPieceComparison.SEARCH_LIMIT &&
        verified.keys.sumOf { it.readSize } <= 2L * io.github.gamesbyian.chunks.engine.StoppedPieceComparison.SEARCH_LIMIT &&
        verified.values.all { it.stopEvidence?.member == target && it.additional > 0 && it.coverage.matched == it.coverage.missing }) {
        val checked = verified.values.toList()
        Text("Stop the whole download · ${observation.key.storedIdentity()}\n${observation.reportedSaveFolder}\n" +
            "Save every file’s progress to review ${target.path}. Refresh and check the files again before copying. Resume manually.")
        OutlinedButton({ if (allowed()) stop(checked) }, touch) { Text("Stop destination for file recovery") }
    }
    if (target == null && stop != null && fullGroup && (observation.completedPayloadBytes ?: 0L) == 0L) {
        val checked = verified.values.toList()
        Text("Stop destination · ${observation.key.storedIdentity()}\n${observation.reportedSaveFolder}\n" +
            "Together these files cover every missing piece. Stop and save this download only. Refresh and select the files again before copying. Resume manually.")
        OutlinedButton({ if (allowed()) stop(checked) }, touch) { Text("Stop destination for group comparison") }
    }
    if (chooseGroup != null && usefulGroup && (fullGroup || (observation.completedPayloadBytes ?: 0L) > 0)) {
        val sources = verified.keys.toList()
        Text("Read these ${sources.size} files and the stopped destination twice to verify the recoverable ranges. Overlapping pieces count once.")
        OutlinedButton({
            if (allowed()) chooseGroup(sources)
        }, touch) { Text("Check sources together with destination") }
    }
    if (canCombine) {
        Text("Choose up to $limit files from stopped transfers or one running seed to check together. Each missing destination piece counts once.")
        val suggested = matches.filter { it.suggestedGain > 0 }
        if (suggested.isNotEmpty()) {
            val sources = suggested.map { it.source }
            OutlinedButton({
                if (allowed()) {
                    report = null
                    group = sources
                }
            }, touch, enabled = selected == null && group != sources) {
                Text("Select suggested files (${sources.size}) · ${suggested.sumOf { it.suggestedGain }} possible bytes")
            }
            if (group == sources) Text("Selected by matching hashes. Review the files below before reading ${group.sumOf { it.readSize }} bytes.")
        }
        if (group.isNotEmpty()) OutlinedButton({
            report = null
            group = emptyList()
        }, touch, enabled = selected == null) { Text("Clear source selection") }
    }
    if (selected != null) OutlinedButton({ checking = null }, touch) { Text("Cancel byte check") }
    matches.forEach { hint ->
        val source = hint.source
        if (source.seeding) Text("Seeding source. A byte check flushes its cache and leaves it running.")
        Text("${source.member?.path ?: source.name} · ${hint.summary()}\n${source.key.storedIdentity()}\n${source.place}")
        if (source.readSize <= io.github.gamesbyian.chunks.engine.StoppedPieceComparison.SEARCH_LIMIT) {
            val match = verified[source]
            if (target == null && stop != null && report != null && hint.rebuildable && selected == null && match != null && match.inProgressPieces == 0 &&
                match.bytes == match.coverage.missing && match.stopEvidence != null) {
                key(match) { ActivePieceImport(engine, observation, match, current) }
            }
            if (target == null && stop != null && report != null && match != null &&
                ((observation.completedPayloadBytes ?: 0L) > 0 || match.bytes == observation.sizeBytes)) {
                Text("Stop destination · ${observation.key.storedIdentity()}\n${observation.reportedSaveFolder}\n" +
                    "This stops the download and saves its pieces. Comparing and copying require separate approval. Resume manually.")
                OutlinedButton({
                    if (allowed()) stop(listOf(match))
                }, touch, enabled = selected == null) { Text("Stop destination for comparison") }
            }
            if (choose != null && report != null && source in verified) {
                OutlinedButton({
                    if (allowed()) choose(source)
                }, touch, enabled = selected == null) {
                    Text("Review this source and the stopped destination")
                }
            }
            if (canCombine) {
                val picked = source in group
                OutlinedButton({
                    report = null
                    group = if (picked) group - source else group + source
                }, touch, enabled = selected == null && (picked || group.size < limit)) {
                    Text(if (picked) "Exclude from byte check" else "Include ${source.readSize} bytes in check")
                }
            } else OutlinedButton({ report = null; checking = listOf(source) }, touch, enabled = selected == null) {
                Text("Read and verify ${source.readSize} source bytes")
            }
        }
    }
    if (canCombine && group.isNotEmpty()) {
        if (selected == null) OutlinedButton({ report = null; checking = group }, touch) {
            Text("Read ${group.sumOf { it.readSize }} bytes and verify selected files (${group.size})")
        } else OutlinedButton({ checking = null }, touch) { Text("Cancel selected file check") }
    }
}

@Composable
private fun RunningSourceStop(engine: io.github.gamesbyian.chunks.engine.LocalTorrentEngine,
                              observation: UnifiedTransferObservation, input: String, target: LocalTransferFile?, current: () -> Boolean) {
    val allowed by rememberUpdatedState(current)
    var offer by remember { mutableStateOf<LocalSwarmSourceStop.Review?>(null) }
    LaunchedEffect(engine, input) {
        offer = withContext(Dispatchers.IO) {
            val task = currentCoroutineContext()
            try { LocalSwarmSourceStop.review(engine, observation, input, target) { task.isActive && allowed() } }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
    }
    val review = offer ?: return
    Text("Running source · ${review.source.key.storedIdentity()}\n${review.source.place}")
    val state = if (review.target.stopped) "Stopped" else "Running"
    Text("$state destination · ${review.target.key.storedIdentity()}\n${review.target.place}")
    review.targetFile?.let { Text("Destination file · ${it.path}") }
    if (review.memberPaths.isNotEmpty()) {
        Text("Stopping this source pauses every file in it. Matching files:")
        for (path in review.memberPaths) Text(path)
    }
    Text("Matching hashes suggest ${review.possible} missing bytes. No file bytes checked. Stop and save only the source, then refresh to check its bytes. The destination stays ${state.lowercase(java.util.Locale.ROOT)}. Resume the source manually.")
    OutlinedButton(onClick = {
        if (allowed() && LocalDetailsRuns.run(mergeReceipt(review.target.key, review.target.token)) {
            LocalSwarmSourceStop.stop(engine, observation, review) { allowed() }.message
        }) offer = null
    }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Stop source for byte check") }
}

@Composable
private fun StoppedMemberRecoveryPanel(engine: io.github.gamesbyian.chunks.engine.LocalTorrentEngine,
    row: UnifiedTransferObservation, member: LocalTransferFile, sources: List<LocalStoppedSwarmReview.Job>,
    current: () -> Boolean) {
    val token = row.localRegistration ?: return
    val receipt = mergeReceipt(row.key, token)
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val allowed by rememberUpdatedState(current)
    val touch = Modifier.heightIn(min = 48.dp)
    var review by remember { mutableStateOf<LocalMemberRecovery.Plan?>(null) }
    var task by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf("") }
    val ready = task == null && LocalDetailsRuns.running[receipt] != true
    Text("Check ${member.path} for complete recovery in its private download folder. The parent folder must still exist.")
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton({
            if (allowed() && ready) {
                review = null
                message = "Checking selected sources and destination…"
                task = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val result = withContext(Dispatchers.IO) {
                            val operation = currentCoroutineContext()
                            try { LocalMemberRecovery.check(engine, row, member, sources) { operation.isActive && allowed() } }
                            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                            catch (_: Exception) { null }
                        }
                        if (allowed()) review = result
                        message = if (review == null) "Cannot confirm this recovery. Check the files and refresh. A transfer that was never started must be started once first. Chunks can rebuild up to 8,192 pieces." else ""
                    } finally { task = null }
                }
                task?.start()
            }
        }, place, enabled = ready) { Text("Check complete file recovery") }
        if (task != null) OutlinedButton({ task?.cancel(); message = "Check cancelled." }, place) { Text("Cancel recovery check") }
    }
    if (message.isNotEmpty()) Text(message)
    val approved = review ?: return
    Text("Recover ${approved.review.evidence.compatible} missing bytes for ${row.key.storedIdentity()}.")
    for (source in sources) Text("From ${source.key.storedIdentity()} · ${source.member?.path ?: source.name} in ${source.place}")
    Text("Create an independent ${member.sizeBytes}-byte copy at ${approved.copy}. Keep existing files, use the new file for this transfer and recheck the entire stopped transfer. An interrupted copy may remain in this folder.")
    OutlinedButton({
        if (ready && allowed() && review === approved) {
            review = null
            val progress = MergeProgress()
            LocalDetailsRuns.run(row.key.infoHash, receipt) {
                activeMerges[receipt] = progress
                try {
                    LocalMemberRecovery.run(engine, approved, app.noBackupFilesDir.canonicalFile,
                        { progress.read = it }, { progress.switching = true }) {
                        !allowed() || !progress.switching && progress.cancelled()
                    }.message
                } finally { activeMerges.remove(receipt) }
            }
        }
    }, touch, enabled = ready) { Text("Create copy and reattach this file") }
}

/** One separately reviewed in-place import. The user already chose upload-only, so
 * libtorrent requests nothing from peers while it writes these exact missing pieces. */
@Composable
internal fun ActivePieceImport(engine: io.github.gamesbyian.chunks.engine.LocalTorrentEngine,
    row: UnifiedTransferObservation, match: LocalStoppedSwarmReview.Suggestion, current: () -> Boolean) {
    val app = LocalContext.current.applicationContext
    val receipt = mergeReceipt(row.key, row.localRegistration ?: return)
    val allowed by rememberUpdatedState(current)
    val scope = rememberCoroutineScope()
    var task by remember { mutableStateOf<Job?>(null) }
    var review by remember { mutableStateOf<LocalActiveMerge.Review?>(null) }
    var read by remember { mutableStateOf(0L) }
    var notice by remember { mutableStateOf("") }
    val ready = task == null && LocalDetailsRuns.running[receipt] != true
    val touch = Modifier.heightIn(min = 48.dp)
    Text("For a running destination already set to upload-only, read both files to check the remaining pieces.")
    OutlinedButton({
        if (ready && allowed()) {
            review = null
            read = 0
            notice = "Checking both files…"
            task = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    review = withContext(Dispatchers.IO) {
                        val job = currentCoroutineContext()
                        LocalActiveMerge.review(engine, row, match, { read = it }) { job.isActive && allowed() }
                    }
                    notice = if (review == null) "Cannot verify this import. Check upload-only and refresh." else ""
                } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { notice = "Could not read both files." }
                finally { task = null }
            }
            task?.start()
        }
    }, touch, enabled = ready) { Text("Check active recovery") }
    if (task != null) {
        KeepScreenOnWhile(true)
        if (read > 0) Text("$read bytes read")
        OutlinedButton({ task?.cancel(); notice = "Check cancelled." }, touch) { Text("Cancel check") }
    }
    if (notice.isNotEmpty()) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    val approved = review ?: return
    Text("Import ${match.bytes} bytes from ${match.source.key.storedIdentity()} in ${match.source.place} into ${row.key.storedIdentity()} at ${approved.file}. The running client writes ${approved.missing.size} missing pieces in place. Upload-only stays on. A submitted piece cannot be withdrawn. Cancelling leaves any verified pieces in place.")
    OutlinedButton({
        if (ready && allowed() && review === approved) {
            review = null
            val progress = MergeProgress(approved.missing.size)
            if (!LocalDetailsRuns.run(row.key.infoHash, receipt) {
                activeMerges[receipt] = progress
                try {
                    val result = LocalActiveMerge.execute(app.noBackupFilesDir.canonicalFile, engine, approved,
                        beforePiece = { index ->
                            if (progress.cancelled()) {
                                progress.cancel = true
                                false
                            } else {
                                progress.dispatched = index + 1
                                true
                            }
                        }) { allowed() && !progress.cancel }
                    when {
                        result == io.github.gamesbyian.chunks.engine.LocalCommandOutcome.VERIFIED ->
                            "Verified ${match.bytes} recovered bytes."
                        progress.cancel -> "Import cancelled. Check verified pieces before taking further action."
                        result == io.github.gamesbyian.chunks.engine.LocalCommandOutcome.REFUSED ->
                            "Active recovery refused. Refresh both transfers."
                        else -> "Active recovery unconfirmed. Recheck files. No retry occurred."
                    }
                } finally { activeMerges.remove(receipt) }
            }) notice = LocalDetailsRuns.LOCKED
        }
    }, touch, enabled = ready) { Text("Import missing pieces while running") }
}

@Composable
private fun ActiveImportReceipt(engine: io.github.gamesbyian.chunks.engine.LocalTorrentEngine,
    row: UnifiedTransferObservation, access: DetailCopyOwner) {
    val app = LocalContext.current.applicationContext
    var result by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(row.progressPpm, access.generation) {
        result = null
        val bytes = withContext(Dispatchers.IO) {
            try {
                LocalActiveMerge.recover(app.noBackupFilesDir.canonicalFile, engine, row) {
                    access.current() && LocalEngineHolder.current() === engine
                }
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (_: Exception) { null }
        }
        if (access.current()) result = when (bytes) {
            is LocalActiveMerge.Recovery.Partial -> "Interrupted import · ${bytes.remaining} bytes still missing. Disk and native pieces agree. No retry or recovered-byte credit."
            is LocalActiveMerge.Recovery.Unread -> "Interrupted import · ${bytes.remaining} bytes still missing in the client's piece map. " +
                "This large file was not read again. Stop and recheck it to confirm. No retry or recovered-byte credit."
            LocalActiveMerge.Recovery.NeedsRecheck -> "Import unconfirmed. Stop and recheck the file. No retry occurred."
            LocalActiveMerge.Recovery.CompleteUnattributed -> "File complete after an interrupted import. Recovered bytes unknown."
            is LocalActiveMerge.Recovery.Verified -> "Active import · ${bytes.bytes} verified bytes"
            is LocalActiveMerge.Recovery.Recorded -> "Active import · ${bytes.bytes} bytes were verified when imported"
            null -> null
        }
    }
    result?.let { Text(it) }
}
