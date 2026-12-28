package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import io.github.gamesbyian.chunks.model.EnvironmentHue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The parts of the interface whose colours can be chosen, as Options shows them. */
internal enum class ColourGroup(val title: String) {
    STATUS("Status badges"), PROGRESS("Progress bars"), RATES("Transfer rates"), RATIO("Ratio"),
    PIECES("Piece map"), STORAGE("Storage"), CONTROLS("Switches and choices"), ACCENT("Interface accent");

    val roles: List<ColourRole> get() = ColourRole.entries.filter { it.group == this }
}

/**
 * One meaning that has a colour. [usual] is the theme's own colour for it. A chosen colour is one of the named hues that
 * clients use too, whose shade follows the theme. Client colours themselves belong to [EnvironmentColourStore].
 */
internal enum class ColourRole(val group: ColourGroup, val label: String, private val usual: () -> Color) {
    STATUS_ACTIVE(ColourGroup.STATUS, "Downloading", { ChunksColors.Cyan }),
    STATUS_COMPLETE(ColourGroup.STATUS, "Sharing or complete", { ChunksColors.Green }),
    STATUS_PAUSED(ColourGroup.STATUS, "Stopped", { ChunksColors.Yellow }),
    STATUS_CHECKING(ColourGroup.STATUS, "Checking", { ChunksColors.Cyan }),
    STATUS_ERROR(ColourGroup.STATUS, "Error", { ChunksColors.Red }),
    STATUS_WAITING(ColourGroup.STATUS, "Waiting or unknown", { ChunksColors.Muted }),
    PROGRESS_ACTIVE(ColourGroup.PROGRESS, "Downloading", { ChunksColors.Cyan }),
    PROGRESS_COMPLETE(ColourGroup.PROGRESS, "Sharing or complete", { ChunksColors.Green }),
    PROGRESS_PAUSED(ColourGroup.PROGRESS, "Stopped", { ChunksColors.Yellow }),
    PROGRESS_CHECKING(ColourGroup.PROGRESS, "Checking", { ChunksColors.Cyan }),
    PROGRESS_ERROR(ColourGroup.PROGRESS, "Error", { ChunksColors.Red }),
    // The neutral outline is too faint to show how much is complete.
    PROGRESS_WAITING(ColourGroup.PROGRESS, "Waiting or unknown", { ChunksColors.TextSecondary }),
    RATE_DOWN(ColourGroup.RATES, "Download", { ChunksColors.Cyan }),
    RATE_UP(ColourGroup.RATES, "Upload", { ChunksColors.Pink }),
    RATIO_REACHED(ColourGroup.RATIO, "1.00 or more", { readable(ChunksColors.Green) }),
    RATIO_BELOW(ColourGroup.RATIO, "Below 1.00", { readable(ChunksColors.Red) }),
    PIECE_VERIFIED(ColourGroup.PIECES, "Downloaded", { ChunksColors.Green }),
    PIECE_RECEIVED(ColourGroup.PIECES, "Partly received", { ChunksColors.Blue }),
    PIECE_REQUESTED(ColourGroup.PIECES, "Downloading", { ChunksColors.Purple }),
    PIECE_AVAILABLE(ColourGroup.PIECES, "Available from peers", { ChunksColors.Cyan }),
    PIECE_ABSENT(ColourGroup.PIECES, "Unavailable from peers", { ChunksColors.Orange }),
    PIECE_RARE(ColourGroup.PIECES, "From one peer only", { ChunksColors.Purple }),
    PIECE_SKIPPED(ColourGroup.PIECES, "Skipped", { ChunksColors.Orange }),
    PIECE_SHARED(ColourGroup.PIECES, "Shared between files", { ChunksColors.PurpleLight }),
    PIECE_MISSING(ColourGroup.PIECES, "Missing", { ChunksColors.Muted }),
    STORAGE_USED(ColourGroup.STORAGE, "Occupied", { ChunksDarkPalette.blue }),
    STORAGE_FREE(ColourGroup.STORAGE, "Free", { ChunksDarkPalette.progressSlot }),
    CONTROL_THUMB(ColourGroup.CONTROLS, "Switches and sliders", { ChunksColors.PurpleLight }),
    CONTROL_CHOICE(ColourGroup.CONTROLS, "Checkboxes and radio buttons", { ChunksColors.PurpleLight }),
    ACCENT(ColourGroup.ACCENT, "Selected tabs, fields and tools", { ChunksColors.PurpleLight });

    /** Read on each use, so it follows the applied theme and the saved choice at once. */
    val color: Color get() = shown(ColourChoices.state.hues[this])

    val chosen: Boolean get() = this in ColourChoices.state.hues

    /** The chosen colour, or [other] where a place has always had a different one of its own. */
    fun or(other: Color): Color = ColourChoices.state.hues[this]?.let(::shown) ?: other

    /** The colour for [hue], or the theme's own without one. */
    fun shown(hue: EnvironmentHue?): Color = when {
        hue == null -> usual()
        // This card is yellow with dark ink in both themes, so its colours don't follow the theme either.
        group == ColourGroup.STORAGE -> Color(hue.argb)
        else -> readable(hue.displayColor)
    }
}

/**
 * [color], moved toward the theme's text colour only as far as it needs to be read as text on every surface. The theme's
 * own accents were chosen for where they are used; a chosen hue can end up anywhere.
 */
private fun readable(color: Color): Color {
    val grounds = listOf(ChunksColors.Background, ChunksColors.Surface, ChunksColors.SurfaceRaised)
    var share = 0f
    while (share < 1f) {
        val shown = lerp(color, ChunksColors.Text, share)
        if (grounds.all { contrast(shown, it) >= 4.5f }) return shown
        share += .05f
    }
    return ChunksColors.Text
}

internal fun contrast(a: Color, b: Color): Float {
    val first = a.luminance() + .05f
    val second = b.luminance() + .05f
    return maxOf(first, second) / minOf(first, second)
}

/** Owner of the chosen interface colours. The applied value is snapshot state; storage happens off the main thread. */
internal object ColourChoices {
    data class State(val hues: Map<ColourRole, EnvironmentHue> = emptyMap(), val ratio: Boolean = true) {
        fun with(role: ColourRole, hue: EnvironmentHue?) = copy(hues = if (hue == null) hues - role else hues + (role to hue))
        /** Theme colours again for these roles. Whether ratios have a colour at all is a separate choice and stays. */
        fun without(roles: Collection<ColourRole>) = copy(hues = hues - roles.toSet())
    }

    private const val FILE = "app-appearance"
    private const val HUES = "colours"
    private const val RATIO = "ratio-colours"

    var state by mutableStateOf(State())
        private set

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Called once before the first frame. An unreadable value keeps the theme's colours. */
    fun load(context: Context) {
        state = try {
            State(read(prefs(context).getString(HUES, null).orEmpty(), strict = false).orEmpty(), prefs(context).getBoolean(RATIO, true))
        } catch (_: Exception) { State() }
    }

    /** Applied only after it was saved, so a restart cannot quietly change the look. */
    suspend fun choose(context: Context, next: State): Boolean {
        val saved = withContext(Dispatchers.IO) {
            prefs(context).edit().putString(HUES, write(next.hues)).putBoolean(RATIO, next.ratio).commit()
        }
        if (saved) state = next
        return saved
    }

    /** "ROLE=HUE" pairs in their fixed order. */
    fun write(hues: Map<ColourRole, EnvironmentHue>): String =
        hues.toSortedMap().entries.joinToString(",") { "${it.key.name}=${it.value.name}" }

    /** With [strict], null when any part is unknown. Otherwise unknown parts, as from a later version, are left out. */
    fun read(text: String, strict: Boolean): Map<ColourRole, EnvironmentHue>? {
        if (text.isEmpty()) return emptyMap()
        val pairs = text.split(',').map { part ->
            val role = ColourRole.entries.firstOrNull { it.name == part.substringBefore('=') }
            val hue = EnvironmentHue.entries.firstOrNull { it.name == part.substringAfter('=', "") }
            if (role == null || hue == null) null else role to hue
        }
        return if (strict && null in pairs) null else pairs.filterNotNull().toMap()
    }
}

/** The one way a ratio is written and coloured: by the two decimals that are shown, never by the exact value behind them. */
internal object RatioDisplay {
    fun text(thousandths: Long): String = String.format(java.util.Locale.US, "%.2f", thousandths / 1_000.0)

    fun reached(shown: String): Boolean = (shown.toDoubleOrNull() ?: 0.0) >= 1.0

    /**
     * What stands behind the "Ratio" label and value. The words keep the theme's text colour. Without colour coding it is
     * the neutral badge. A last-known ratio ([fresh] is false) has a fainter one.
     */
    fun ground(shown: String, fresh: Boolean = true): Color = if (!ColourChoices.state.ratio) ChunksColors.SurfaceRaised
        else subdued((if (reached(shown)) ColourRole.RATIO_REACHED else ColourRole.RATIO_BELOW).color, if (fresh) .42f else .22f)
}

/** [color] mixed into the surface by at most [most], and less where the theme's text would be hard to read on it. */
internal fun subdued(color: Color, most: Float): Color {
    var share = most
    while (share > 0f) {
        val ground = lerp(ChunksColors.SurfaceRaised, color, share)
        if (contrast(ChunksColors.Text, ground) >= 4.5f) return ground
        share -= .02f
    }
    return ChunksColors.SurfaceRaised
}
