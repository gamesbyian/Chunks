package io.github.gamesbyian.chunks

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable

/**
 * Where Back leads from a screen that another screen opened: the names of the screens left behind, nearest last. It is one
 * short text so that it survives rotation. Navigation only; no draft and no command.
 */
internal object ScreenReturns {
    private const val SEPARATOR = ">"
    private const val MOST = 6

    fun open(behind: String, tool: Section, from: Section): String {
        val trail = names(behind) + from.name
        // Opening a screen that is already behind this one goes back to it instead of growing the trail.
        val again = trail.indexOf(tool.name)
        return (if (again >= 0) trail.take(again) else trail).takeLast(MOST).joinToString(SEPARATOR)
    }

    fun nearest(behind: String): Section? = names(behind).lastOrNull()?.let { name -> Section.entries.firstOrNull { it.name == name } }

    fun leave(behind: String): String = names(behind).dropLast(1).joinToString(SEPARATOR)

    private fun names(behind: String) = behind.split(SEPARATOR).filter { it.isNotEmpty() }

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
internal fun ScreenBack(section: Section, behind: String, fromTransfers: Boolean, leave: () -> Unit, leaveLocal: () -> Unit) {
    val returns = !ScreenReturns.root(section) && ScreenReturns.nearest(behind) != null
    val local = section == Section.LOCAL && fromTransfers
    BackHandler(returns || local) { if (local) leaveLocal() else leave() }
}
