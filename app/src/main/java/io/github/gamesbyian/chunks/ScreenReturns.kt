package io.github.gamesbyian.chunks

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message

internal enum class Section(private val labelMessage: Message) {
    TRANSFERS(message("common.transfers", "Transfers")), COMBINED(message("common.all_clients", "All clients")), PLACES(message("screen_returns.places", "Places")), ORGANIZE(message("common.organize", "Organize")), SERVER(message("common.connections",
        "Connections")), ARCHIVES(message("screen_returns.zip_review",
        "ZIP review")), CREATE(message("screen_returns.create",
        "Create")), SEEDING(message("common.seeding_rules_2",
        "Seeding rules")), MEDIA(message("screen_returns.artwork_info",
        "Artwork & info")), LOCAL(message("common.transfers_on_this_device",
        "Transfers on this device")), OPTIONS(message("common.options",
        "Options")), ADD_CHOOSE(message("common.add",
        "Add")), ROUTING(message("common.smart_routing",
        "Smart Routing")), NAMES(message("screen_returns.names",
        "Names")), SNAPSHOT(message("screen_returns.inventory_backup",
        "Inventory backup")), SNAPSHOT_INSPECT(message("screen_returns.inspect_backup",
        "Inspect backup")), DISCOVER(message("common.discover",
        "Discover"));
    val label: String get() = labelMessage.text
}

// Only privacy-gated, non-mutating navigation is kept through Activity/process
// recreation. No authenticated server, command, selected hash or Add draft is saved.
internal val SectionRestoreSaver = Saver<MutableState<Section>, String>(
    save = { NavigationRestorePolicy.restorableSection(it.value.name) },
    restore = { saved ->
        mutableStateOf(Section.valueOf(NavigationRestorePolicy.restorableSection(saved)))
    }
)

/** Screens left behind a tool, with the nearest return destination last. */
internal object ScreenReturns {
    private const val SEPARATOR = ">"
    private const val MOST = 6

    val saver = Saver<MutableState<List<Section>>, String>(
        save = { encode(it.value) },
        restore = { mutableStateOf(decode(it)) }
    )

    fun open(behind: List<Section>, tool: Section, from: Section): List<Section> {
        val trail = behind + from
        // Opening a screen already behind this one returns to it.
        val again = trail.indexOf(tool)
        return (if (again >= 0) trail.take(again) else trail).takeLast(MOST)
    }

    fun encode(behind: List<Section>): String = behind.joinToString(SEPARATOR) { it.name }

    fun decode(saved: String): List<Section> {
        if (saved.isEmpty()) return emptyList()
        val names = saved.split(SEPARATOR, limit = MOST + 1)
        if (names.size > MOST) return emptyList()
        return names.map { name -> Section.entries.firstOrNull { it.name == name } ?: return emptyList() }
    }

    /** The footer's own screens, and the lists behind them: nothing stands behind these. */
    fun root(section: Section): Boolean = when (section) {
        Section.TRANSFERS, Section.COMBINED, Section.LOCAL, Section.OPTIONS, Section.ADD_CHOOSE -> true
        else -> false
    }
}

/**
 * The one system Back for whole screens, whether pressed or swiped from the edge. It stands before every screen's content, so
 * a dialog, an open panel or a screen's own nested page always goes first. Without a screen to return to it is off, and
 * Android leaves the app as from any first screen.
 */
@Composable
internal fun ScreenBack(section: Section, previous: Section?, fromTransfers: Boolean, leave: () -> Unit, leaveLocal: () -> Unit) {
    val returns = !ScreenReturns.root(section) && previous != null
    val local = section == Section.LOCAL && fromTransfers
    BackHandler(returns || local) { if (local) leaveLocal() else leave() }
}
