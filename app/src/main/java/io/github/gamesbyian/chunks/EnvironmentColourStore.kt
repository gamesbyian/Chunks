package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.runtime.mutableIntStateOf
import io.github.gamesbyian.chunks.model.EnvironmentHue
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentPalette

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
            val id = key.substringAfter('_').takeIf { TransferListSortStore.validEnvironment(it) } ?: continue
            val hue = EnvironmentHue.entries.firstOrNull { it.name == value } ?: continue
            target[EnvironmentId(id)] = hue
        }
        EnvironmentPalette.State(automatic, chosen)
    }

    /** A badge observes the visibility and the effective hue for just its own environment. */
    fun badgeAppearance(environment: EnvironmentId?): Pair<Boolean, EnvironmentHue?> = synchronized(persistenceLock) {
        val enabled = showEnvironmentColours()
        if (!enabled || environment == null || !TransferListSortStore.validEnvironment(environment.value))
            return@synchronized enabled to null

        fun savedHue(prefix: String): EnvironmentHue? {
            val name = try {
                preferences.getString(prefix + environment.value, null)
            } catch (_: ClassCastException) {
                null
            }
            return EnvironmentHue.entries.firstOrNull { it.name == name }
        }
        enabled to (savedHue("user_") ?: savedHue("auto_"))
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
        if (!TransferListSortStore.validEnvironment(id.value)) return@synchronized false
        if (!preferences.edit().putString("user_" + id.value, hue.name).commit()) return@synchronized false
        changed()
        true
    }

    fun restoreAutomatic(id: EnvironmentId): Boolean = synchronized(persistenceLock) {
        if (!TransferListSortStore.validEnvironment(id.value)) return@synchronized false
        if (!preferences.edit().remove("user_" + id.value).commit()) return@synchronized false
        changed()
        true
    }
}
