package io.github.gamesbyian.chunks

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver

internal enum class Section(val label: String) {
    TRANSFERS("Transfers"), COMBINED("All clients"), PLACES("Places"), ORGANIZE("Organize"), SERVER("Connections"), ARCHIVES("ZIP review"), CREATE("Create"), SEEDING("Seeding rules"), MEDIA("Artwork & info"), LOCAL("Transfers on this device"), OPTIONS("Options"), ADD_CHOOSE("Add"), ROUTING("Smart Routing"), NAMES("Names"), SNAPSHOT("Inventory backup"), SNAPSHOT_INSPECT("Inspect backup"), DISCOVER("Discover")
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
