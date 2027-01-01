package io.github.gamesbyian.chunks.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.NativeClientSettingsTarget
import io.github.gamesbyian.chunks.ScreenReturns
import io.github.gamesbyian.chunks.Section
import io.github.gamesbyian.chunks.SectionRestoreSaver
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots

/**
 * One-shot requests from navigation to the screen it opens, and what that screen reports back.
 * Composition lifetime only: never saved or retained across Activity recreation.
 */
internal class CatalogNavigationState {
    // One-shot Options navigation is bound to the chosen client, with no settings write authority.
    var clientSettingsRequested by mutableStateOf<NativeClientSettingsTarget?>(null)
    var returnToCatalogRevision by mutableLongStateOf(0L)
    var showAllEnvironmentsRevision by mutableLongStateOf(0L)
    var consumedShowAllEnvironmentsRevision by mutableLongStateOf(0L)
    // View-only one-shot canonical catalog focus; never a login, Add target,
    // RPC account or authority. The browser consumes this exact stable ID.
    var savedProfileCatalogFocus by mutableStateOf<String?>(null)
    var localReturnFocus by mutableStateOf<String?>(null)
    var combinedDetailsVisible by mutableStateOf(false)
}

/**
 * Which screen is shown and where Back leads. Navigation only: no command, draft, credential or selection
 * lives here, and no method sends anything to a client.
 */
internal class AppNavigation(
    sectionState: MutableState<Section>,
    behindState: MutableState<List<Section>>,
    combinedFromLocalState: MutableState<Boolean>,
    combinedFromConnectionsState: MutableState<Boolean>,
    localFromCombinedState: MutableState<Boolean>,
    val catalog: CatalogNavigationState
) {
    var section by sectionState
    /** A screen that another screen opened returns to it, by its own Back and by the system's. */
    var screensBehind by behindState
        private set
    private var combinedFromLocal by combinedFromLocalState
    private var combinedFromConnections by combinedFromConnectionsState
    /** When entering local from Combined, the local device's own Back returns there. */
    var localFromCombined by localFromCombinedState
        private set

    fun openTool(tool: Section, from: Section) {
        screensBehind = ScreenReturns.open(screensBehind, tool, from)
        section = tool
    }

    fun leaveTool() {
        // Returning to the local device: the button that opened this tool regains focus.
        val origin = screensBehind.lastOrNull() ?: Section.LOCAL
        if (origin == Section.LOCAL || origin == Section.OPTIONS) catalog.localReturnFocus = section.name
        screensBehind = screensBehind.dropLast(1)
        section = origin
    }

    /** For screens that the connected client's own list opens too. */
    fun leaveClientScreen() { if (screensBehind.isEmpty()) section = Section.TRANSFERS else leaveTool() }

    fun forgetReturnTrail() { screensBehind = emptyList() }

    fun leaveLocal() {
        val returnToCombined = localFromCombined
        localFromCombined = false
        section = if (returnToCombined) Section.COMBINED else Section.LOCAL
    }

    /** The local device's own list, with Back staying on it. */
    fun openLocal() {
        localFromCombined = false
        section = Section.LOCAL
    }

    /** The local device's list opened from the all-clients list, which Back returns to. */
    fun openLocalFromCombined() {
        localFromCombined = true
        section = Section.LOCAL
    }

    /** Remembers that the next local screen was reached from the all-clients list, without moving yet. */
    fun enteringLocalFromCombined() { localFromCombined = true }

    fun showAllClientsFromLocal() {
        localFromCombined = false
        combinedFromLocal = true
        showAllClients()
    }

    fun showAllClientsFromServer() {
        combinedFromLocal = false
        showAllClients()
    }

    private fun showAllClients() {
        catalog.savedProfileCatalogFocus = null
        catalog.showAllEnvironmentsRevision++
        section = Section.COMBINED
    }

    /**
     * The all-clients list narrowed to one client. This is a view filter, never an implicit Connect or a
     * write. An earlier "show all" request is spent, so that it cannot undo the narrowing.
     */
    fun focusClient(profileId: String) {
        catalog.consumedShowAllEnvironmentsRevision = catalog.showAllEnvironmentsRevision
        catalog.savedProfileCatalogFocus = profileId
        section = Section.COMBINED
    }

    /** [focusClient] as reached from Connections, which its Back returns to. */
    fun showClientFromConnections(profileId: String) {
        combinedFromConnections = true
        focusClient(profileId)
    }

    /** [focusClient] for a transfer that was just added. */
    fun showClientOfAddedTransfer(client: EnvironmentId) {
        combinedFromConnections = client != EnvironmentSnapshots.LOCAL
        combinedFromLocal = !combinedFromConnections
        focusClient(client.value)
    }

    fun backFromCombined(serverConnected: Boolean) {
        // An explicit saved-profile deep link must return to
        // Connections, not the old local/server-specific lists.
        val returnToConnections = combinedFromConnections
        combinedFromConnections = false
        val returnToLocal = combinedFromLocal || !serverConnected
        localFromCombined = false
        section = when {
            returnToConnections -> Section.SERVER
            returnToLocal -> Section.LOCAL
            else -> Section.TRANSFERS
        }
    }

    fun returnFromAdd() {
        section = Section.COMBINED
        combinedFromConnections = false
        catalog.returnToCatalogRevision++
    }

    /** The footer's Transfers. True when the list was already in front, so that it goes to its first row. */
    fun footerTransfers(): Boolean {
        val retapped = section == Section.COMBINED && !catalog.combinedDetailsVisible
        section = Section.COMBINED
        combinedFromConnections = false
        catalog.returnToCatalogRevision++
        return retapped
    }

    fun footerConnections() {
        screensBehind = emptyList()
        section = Section.SERVER
    }
}

@Composable
internal fun rememberAppNavigation(): AppNavigation {
    // Open the canonical catalog by default. A saved login can temporarily
    // delegate its one read-only reconnect to the existing Connections owner.
    val section = rememberSaveable(saver = SectionRestoreSaver) { mutableStateOf(Section.COMBINED) }
    val behind = rememberSaveable(saver = ScreenReturns.saver) { mutableStateOf(emptyList<Section>()) }
    val combinedFromLocal = rememberSaveable { mutableStateOf(false) }
    val combinedFromConnections = rememberSaveable { mutableStateOf(false) }
    val localFromCombined = rememberSaveable { mutableStateOf(false) }
    val catalog = remember { CatalogNavigationState() }
    return remember(section, behind) {
        AppNavigation(section, behind, combinedFromLocal, combinedFromConnections, localFromCombined, catalog)
    }
}
