package io.github.gamesbyian.chunks

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.TransferRowPresentation
import io.github.gamesbyian.chunks.model.UnifiedTransferDetail
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation

private val LocalExploreChunks = staticCompositionLocalOf<(() -> Unit)?> { null }

@Composable
internal fun ExploreChunksEntry() {
    val enter = LocalExploreChunks.current ?: return
    OutlinedButton(onClick = enter, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(tr("explore_chunks.explore", "Explore Chunks"))
    }
}

/** The sample never mounts the real browsing, Add, settings or connection owners. */
@Composable
internal fun ExploreChunksHost(incomingAdd: Boolean, realApp: @Composable () -> Unit) {
    var exploring by rememberSaveable { mutableStateOf(false) }
    val state = rememberSaveableStateHolder()
    if (exploring && !incomingAdd) {
        ExploreChunksScreen { exploring = false }
    } else {
        if (exploring) SideEffect { exploring = false }
        state.SaveableStateProvider("chunks") {
            CompositionLocalProvider(LocalExploreChunks provides { exploring = true }) { realApp() }
        }
    }
}

private enum class SampleState {
    DOWNLOADING, WAITING, CHECKING, COMPLETE, FINISHED, PAUSED, OFFLINE, LOCKED, MISSING, REMOVED
}

private data class SampleJob(val id: Int, val name: String, val client: Int, val initial: SampleState) {
    val key = UnifiedTransferKey.of(EnvironmentId("example-client-$client"), id.toString(16).padStart(40, '0'))

    fun observation(state: SampleState): UnifiedTransferObservation {
        val progress = when (state) {
            SampleState.COMPLETE, SampleState.FINISHED -> 1_000_000
            SampleState.WAITING, SampleState.OFFLINE, SampleState.LOCKED -> 0
            else -> 400_000
        }
        val active = state == SampleState.DOWNLOADING || state == SampleState.COMPLETE
        return UnifiedTransferObservation(key, name, name, SAMPLE_BYTES, progress, active,
            if (state == SampleState.DOWNLOADING) 31_744L else 0L,
            if (state == SampleState.COMPLETE) 512L else 0L,
            if (active) 3 else 0, hasError = state == SampleState.MISSING,
            waitingToDownload = state == SampleState.WAITING,
            checkingExistingData = state == SampleState.CHECKING,
            reportedSaveFolder = "/example/Downloads")
    }
}

private const val SAMPLE_BYTES = 1_048_576L

private val sampleInventory = listOf(
    SampleJob(1, "Aurora Panorama.jpg", 0, SampleState.DOWNLOADING),
    SampleJob(2, "Cedar Trail.jpg", 1, SampleState.MISSING),
    SampleJob(3, "Old Mill.png", 2, SampleState.WAITING),
    SampleJob(4, "Glacier Map.pdf", 0, SampleState.CHECKING),
    SampleJob(5, "Mountain Observatory.png", 1, SampleState.COMPLETE),
    SampleJob(6, "Wildflowers.jpg", 3, SampleState.OFFLINE),
    SampleJob(7, "Coastal Path.png", 4, SampleState.LOCKED),
    SampleJob(8, "River Crossing.jpg", 0, SampleState.FINISHED),
    SampleJob(9, "Lighthouse.jpg", 0, SampleState.REMOVED)
)

private fun sampleClient(index: Int): String = when (index) {
    0 -> tr("explore_chunks.example_device", "Example device")
    1 -> tr("explore_chunks.example_qbittorrent", "Example qBittorrent")
    2 -> tr("explore_chunks.example_transmission", "Example Transmission")
    3 -> tr("explore_chunks.example_rtorrent", "Example rTorrent")
    else -> tr("explore_chunks.example_deluge", "Example Deluge")
}

@Composable
private fun ExploreChunksScreen(exit: () -> Unit) {
    var destination by rememberSaveable { mutableStateOf(FooterDestination.TRANSFERS) }
    var selected by rememberSaveable { mutableStateOf<Int?>(null) }
    var states by rememberSaveable { mutableStateOf(ArrayList(sampleInventory.map { it.initial.name })) }
    var query by rememberSaveable { mutableStateOf("") }
    var places by rememberSaveable { mutableStateOf(ArrayList(sampleInventory.map { it.client })) }
    var favorites by rememberSaveable { mutableStateOf(arrayListOf<Int>()) }
    var onlyFavorites by rememberSaveable { mutableStateOf(false) }
    var includeFinished by rememberSaveable { mutableStateOf(true) }
    var batch by rememberSaveable { mutableStateOf(false) }
    var picked by rememberSaveable { mutableStateOf(arrayListOf<Int>()) }
    var note by rememberSaveable { mutableStateOf<String?>(null) }
    fun change(index: Int, state: SampleState) { states = ArrayList(states).apply { this[index] = state.name } }
    fun go(to: FooterDestination) { destination = to; selected = null; note = null }
    BackHandler {
        when {
            selected != null -> selected = null
            destination != FooterDestination.TRANSFERS -> go(FooterDestination.TRANSFERS)
            else -> exit()
        }
    }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(tr("explore_chunks.explore", "Explore Chunks"), style = MaterialTheme.typography.titleLarge)
            Text(tr("explore_chunks.fictional_examples", "You’re using fictional examples. All transfers, files and connections here are simulated."),
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(exit, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("explore_chunks.exit", "Return to Chunks"))
            }
        }
        Box(Modifier.weight(1f)) {
            val index = selected
            when {
                index != null -> SampleDetails(
                    sampleInventory[index].copy(client = places[index]), SampleState.valueOf(states[index]), note,
                    back = { selected = null; note = null }, change = { change(index, it) }, report = { note = it },
                    favorite = index in favorites,
                    toggleFavorite = { favorites = ArrayList(if (index in favorites) favorites - index else favorites + index) },
                    move = { client -> places = ArrayList(places).apply { this[index] = client } }
                )
                destination == FooterDestination.ADD -> SampleAdd(goBack = { go(FooterDestination.TRANSFERS) }) { start ->
                    change(sampleInventory.lastIndex, if (start) SampleState.DOWNLOADING else SampleState.PAUSED)
                    query = ""
                    go(FooterDestination.TRANSFERS)
                    selected = sampleInventory.lastIndex
                }
                destination == FooterDestination.CONNECTIONS -> SampleConnections(
                    offline = states[5] == SampleState.OFFLINE.name,
                    reconnect = { change(5, SampleState.PAUSED) }
                )
                destination == FooterDestination.OPTIONS -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                    Text(tr("explore_chunks.reset_explains", "Reset brings back the original example transfers and clears your practice changes."))
                    OutlinedButton({ includeFinished = !includeFinished }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (includeFinished) tr("explore_chunks.hide_finished", "Hide finished examples")
                        else tr("explore_chunks.show_finished", "Show finished examples"))
                    }
                    OutlinedButton({
                        states = ArrayList(sampleInventory.map { it.initial.name })
                        places = ArrayList(sampleInventory.map { it.client })
                        favorites = arrayListOf()
                        onlyFavorites = false
                        includeFinished = true
                        query = ""
                        batch = false
                        picked = arrayListOf()
                        go(FooterDestination.TRANSFERS)
                    }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("explore_chunks.reset", "Reset examples")) }
                }
                else -> LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        OutlinedTextField(query, { query = it.take(96) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                            label = { Text(tr("explore_chunks.find_examples", "Find an example transfer")) })
                        OutlinedButton({ onlyFavorites = !onlyFavorites }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(if (onlyFavorites) tr("explore_chunks.show_all_examples", "Show all examples")
                            else tr("explore_chunks.show_favorites", "Show example favorites"))
                        }
                        OutlinedButton({
                            batch = !batch
                            picked = arrayListOf()
                        }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(if (batch) tr("explore_chunks.done_selecting", "Done selecting") else tr("explore_chunks.select_examples", "Select transfers"))
                        }
                        if (batch && picked.isNotEmpty()) OutlinedButton({
                            picked.forEach { change(it, SampleState.PAUSED) }
                            batch = false
                            picked = arrayListOf()
                        }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("explore_chunks.pause_selected", "Pause selected examples")) }
                    }
                    val shown = sampleInventory.indices.filter { i ->
                        states[i] != SampleState.REMOVED.name && sampleInventory[i].name.contains(query, ignoreCase = true) &&
                            (!onlyFavorites || i in favorites) &&
                            (includeFinished || states[i] !in setOf(SampleState.COMPLETE.name, SampleState.FINISHED.name))
                    }
                    if (shown.isEmpty()) item {
                        Text(tr("explore_chunks.no_examples_match", "No examples match this view."))
                    }
                    items(shown, key = { sampleInventory[it].id }) { i ->
                        val job = sampleInventory[i].copy(client = places[i])
                        val sample = SampleState.valueOf(states[i])
                        val row = job.observation(sample)
                        CombinedTransferRow(row, sampleClient(job.client), null, source = sampleSource(row, sample),
                            selection = if (batch && sample !in setOf(SampleState.OFFLINE, SampleState.LOCKED))
                                i in picked else null, onSelect = { on ->
                                picked = ArrayList(if (on) picked + i else picked - i)
                            },
                            onDetails = { selected = i }, presentation = TransferRowPresentation(textOnly = true))
                    }
                }
            }
        }
        AuthenticatedTransfersFooter(optionsOpen = null, onTransfers = { go(FooterDestination.TRANSFERS) },
            onAdd = { go(FooterDestination.ADD) }, onOptions = { go(FooterDestination.OPTIONS) },
            onConnections = { go(FooterDestination.CONNECTIONS) }, activeDestination = destination)
    }
}

private fun sampleSource(row: UnifiedTransferObservation, state: SampleState): EnvironmentTransferSnapshot {
    val availability = when (state) {
        SampleState.OFFLINE -> EnvironmentAvailability.OFFLINE
        SampleState.LOCKED -> EnvironmentAvailability.LOCKED
        else -> EnvironmentAvailability.LIVE
    }
    return EnvironmentTransferSnapshot(row.key.environment, availability, availability == EnvironmentAvailability.LIVE,
        0L, if (availability == EnvironmentAvailability.LOCKED) emptyList() else listOf(row))
}

@Composable
private fun SampleDetails(
    job: SampleJob, state: SampleState, note: String?, back: () -> Unit,
    change: (SampleState) -> Unit, report: (String) -> Unit,
    favorite: Boolean, toggleFavorite: () -> Unit, move: (Int) -> Unit
) {
    val row = job.observation(state)
    val read = when (state) {
        SampleState.OFFLINE -> TransferDetailReadState.OFFLINE
        SampleState.LOCKED -> TransferDetailReadState.LOCKED
        else -> TransferDetailReadState.CURRENT
    }
    UnifiedTransferDetailPanel(
        detail = UnifiedTransferDetail(job.key, read, row, null, emptyList()),
        environmentLabel = sampleClient(job.client),
        onBack = back,
        startStop = if (read == TransferDetailReadState.CURRENT && state != SampleState.MISSING) ({ _, cell ->
            val active = row.started == true
            OutlinedButton({ change(if (active) SampleState.PAUSED else SampleState.DOWNLOADING) }, modifier = cell.heightIn(min = 48.dp)) {
                Text(if (active) tr("common.pause", "Pause") else tr("common.start", "Start"))
            }
        }) else null,
        startStopResult = listOfNotNull(note),
        sampleSections = {
            InSection(DetailsSection.FILES) {
                Text(job.name)
                if (state == SampleState.COMPLETE || state == SampleState.FINISHED) OutlinedButton({
                    report(tr("explore_chunks.sample_file_opened", "In the real app, this opens the downloaded file in a viewer."))
                }) { Text(tr("explore_chunks.open_sample_file", "Open example file")) }
                else Text(tr("explore_chunks.sample_file_waiting", "This example file is still waiting to finish."))
                note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            InSection(DetailsSection.DIAGNOSTICS) {
                if (state == SampleState.MISSING) {
                    Text(tr("explore_chunks.example_missing_file", "This example transfer stopped because a file was moved."))
                    OutlinedButton({
                        change(SampleState.PAUSED)
                        report(tr("explore_chunks.example_file_found", "Example file found. Start when you’re ready."))
                    }) { Text(tr("explore_chunks.find_example_file", "Find the example file")) }
                } else Text(tr("explore_chunks.example_read_only_check", "Diagnostics explains what the client reports about this transfer."))
                note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            InSection(DetailsSection.STORAGE) {
                Text(tr("explore_chunks.example_downloads_folder", "Example Downloads folder"))
            }
            InSection(DetailsSection.PIECES) {
                val count = when (state) {
                    SampleState.COMPLETE, SampleState.FINISHED -> 16
                    SampleState.WAITING, SampleState.OFFLINE, SampleState.MISSING -> 0
                    else -> 6
                }
                val checked = ColourRole.ACCENT.color
                Text(tr("explore_chunks.example_piece_count", "{count} of 16 example pieces have been checked.", count))
                PieceGrid(job.key.infoHash, List(16) { n ->
                    PieceCell(n, 1, if (n < count) listOf(checked to 1) else emptyList())
                }, ColourRole.PIECE_MISSING.color)
            }
            if (read == TransferDetailReadState.CURRENT) {
                InSection(DetailsSection.COPY) {
                    val next = if (job.client == 0) 2 else 0
                    Text(tr("explore_chunks.example_move_explains", "Move the example job to another client. This practice move leaves the example files where they are."))
                    OutlinedButton({
                        move(next)
                        report(tr("explore_chunks.example_moved", "Example job moved."))
                    }) { Text(tr("explore_chunks.example_move_to", "Move example to {client}", sampleClient(next))) }
                    note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                InSection(DetailsSection.COLLECTIONS) {
                    OutlinedButton(toggleFavorite, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (favorite) tr("explore_chunks.remove_example_favorite", "Remove from example favorites")
                        else tr("explore_chunks.add_example_favorite", "Add to example favorites"))
                    }
                }
            }
        }
    )
}

@Composable
private fun SampleAdd(goBack: () -> Unit, submit: (Boolean) -> Unit) {
    var start by rememberSaveable { mutableStateOf(true) }
    var secondFolder by rememberSaveable { mutableStateOf(false) }
    UniversalAddForm(
        capabilities = UniversalAddClientCapabilities.LOCAL.copy(artworkChoice = false, originalSourcePolicy = false),
        chosen = UniversalAddChosen.torrent("example", sampleInventory.last().name, SAMPLE_BYTES, 1, canChange = false),
        source = {},
        destination = { Text(sampleClient(0)) },
        place = UniversalAddPlaceLine(if (secondFolder) tr("explore_chunks.example_pictures_folder", "Example Pictures folder")
            else tr("explore_chunks.example_downloads_folder", "Example Downloads folder")),
        changePlace = {
            OutlinedButton({ secondFolder = !secondFolder }) {
                Text(if (secondFolder) tr("explore_chunks.example_downloads_folder", "Example Downloads folder")
                else tr("explore_chunks.example_pictures_folder", "Example Pictures folder"))
            }
        },
        start = UniversalAddToggle(start, true) { start = it },
        files = {},
        artwork = null,
        warnings = { Text(tr("explore_chunks.sample_add_explains", "This adds an example to the demo. No data is downloaded or shared.")) },
        options = {},
        submit = UniversalAddAction(true, { submit(start) }),
        status = {},
        onBack = goBack,
        simulated = true
    )
}

@Composable
private fun SampleConnections(offline: Boolean, reconnect: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("common.connections", "Connections"), style = MaterialTheme.typography.titleLarge)
        Text(tr("explore_chunks.connections_explain", "The example device downloads here. The example remote clients represent other machines."))
        for (index in 0..4) SettingsCard {
            Text(sampleClient(index), style = MaterialTheme.typography.titleSmall)
            Text(when (index) {
                3 -> if (offline) tr("explore_chunks.example_offline", "Simulated offline connection")
                    else tr("explore_chunks.example_available", "Simulated available connection")
                4 -> tr("explore_chunks.example_locked", "Simulated locked connection")
                else -> tr("explore_chunks.example_available", "Simulated available connection")
            })
            if (index == 3 && offline) OutlinedButton(reconnect, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("explore_chunks.reconnect_example", "Reconnect the example client"))
            }
        }
    }
}
