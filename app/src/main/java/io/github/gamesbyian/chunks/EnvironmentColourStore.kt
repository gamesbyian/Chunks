package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import io.github.gamesbyian.chunks.model.EnvironmentHue
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class EnvironmentAppearance(
    val palette: EnvironmentPalette.State = EnvironmentPalette.State(emptyMap(), emptyMap()),
    val shown: Boolean = true,
    val readFailed: Boolean = false
) {
    fun displayedHue(id: EnvironmentId?) = if (shown && id != null) palette.hueOf(id) else null
}

internal val LocalEnvironmentAppearance = compositionLocalOf { EnvironmentAppearance() }

/** Share one off-main palette observation among all screens hosted by this theme. */
@Composable
internal fun ProvideEnvironmentAppearance(content: @Composable () -> Unit) {
    val context = LocalContext.current.applicationContext
    val appearance = produceState(EnvironmentAppearance(), context, EnvironmentColourStore.revision) {
        value = try {
            withContext(Dispatchers.IO) { EnvironmentColourStore(context).appearance() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: RuntimeException) {
            value.copy(readFailed = true)
        }
    }
    CompositionLocalProvider(LocalEnvironmentAppearance provides appearance.value, content = content)
}

/** Persists automatic and user-chosen environment colours by stable environment ID. */
internal class EnvironmentColourStore(context: Context) {
    companion object {
        // Multiple screens use separate store instances backed by one preferences
        // file. A shared lock makes assign+commit atomic so overlapping effects
        // cannot pick the same "unused" automatic hue for separate profiles.
        private val persistenceLock = Any()
        // Colour changes invalidate already composed badges across navigation.
        private val paletteRevision = mutableIntStateOf(0)
        val revision: Int get() = paletteRevision.intValue
        private fun changed() { paletteRevision.intValue++ }
    }

    private val preferences = context.applicationContext.getSharedPreferences(
        "chunks-environment-colours-v1", Context.MODE_PRIVATE
    )

    fun load(): EnvironmentPalette.State = synchronized(persistenceLock) {
        val automatic = mutableMapOf<EnvironmentId, EnvironmentHue>()
        val chosen = mutableMapOf<EnvironmentId, EnvironmentHue>()
        for ((key, value) in preferences.all) {
            val target = when {
                key.startsWith("auto_") -> automatic
                key.startsWith("user_") -> chosen
                else -> continue
            }
            val id = key.substringAfter('_').takeIf { EnvironmentId.isStoredKey(it) } ?: continue
            val hue = EnvironmentHue.entries.firstOrNull { it.name == value } ?: continue
            target[EnvironmentId(id)] = hue
        }
        EnvironmentPalette.State(automatic, chosen)
    }

    fun appearance(): EnvironmentAppearance = synchronized(persistenceLock) {
        EnvironmentAppearance(load(), showEnvironmentColours())
    }

    /** Global presentation preference, independent of per-profile saved hues. */
    fun showEnvironmentColours(): Boolean = synchronized(persistenceLock) {
        preferences.getBoolean("show_environment_colours", true)
    }

    /** Immediately invalidates all observing screens only after a durable save. */
    fun setShowEnvironmentColours(show: Boolean): Boolean = synchronized(persistenceLock) {
        if (!preferences.edit().putBoolean("show_environment_colours", show).commit())
            return@synchronized false
        changed()
        true
    }

    /** Assigns and saves automatic colours for any newly seen environment. */
    fun ensure(configured: List<EnvironmentId>): EnvironmentPalette.State = synchronized(persistenceLock) {
        val before = load()
        val after = EnvironmentPalette.assign(before, configured)
        val added = after.automatic - before.automatic.keys
        if (added.isEmpty()) return@synchronized after
        val persisted = preferences.edit().apply {
            added.forEach { (id, hue) -> putString("auto_" + id.value, hue.name) }
        }.commit()
        if (!persisted) return@synchronized before // Never claim an unsaved assignment.
        changed()
        after
    }

    fun choose(id: EnvironmentId, hue: EnvironmentHue): Boolean = synchronized(persistenceLock) {
        if (!EnvironmentId.isStoredKey(id.value)) return@synchronized false
        if (!preferences.edit().putString("user_" + id.value, hue.name).commit()) return@synchronized false
        changed()
        true
    }

    fun restoreAutomatic(id: EnvironmentId): Boolean = synchronized(persistenceLock) {
        if (!EnvironmentId.isStoredKey(id.value)) return@synchronized false
        if (!preferences.edit().remove("user_" + id.value).commit()) return@synchronized false
        changed()
        true
    }
}
