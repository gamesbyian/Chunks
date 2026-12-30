package io.github.gamesbyian.chunks.model

/**
 * Identity colours for environments, drawn from Chunks' own accent palette
 * (never black or white). Error red and warning yellow come last in the
 * automatic order so an environment rarely looks like a status.
 */
enum class EnvironmentHue(val label: String, val argb: Long) {
    CYAN("Cyan", 0xFF00D4FF), BLUE("Blue", 0xFF3B82FF), PINK("Pink", 0xFFFF4EC4),
    GREEN("Green", 0xFF22D97A), ORANGE("Orange", 0xFFFF8A3D), PURPLE("Purple", 0xFFA56BFF),
    LAVENDER("Lavender", 0xFFC4A2FF), YELLOW("Yellow", 0xFFFFD93D), RED("Red", 0xFFFF4E5C)
}

/**
 * Automatic colours are assigned once per stable environment ID and then kept,
 * so renaming, reordering, disconnecting or restarting never changes them. A
 * user choice overrides the automatic one and may deliberately repeat a hue.
 */
object EnvironmentPalette {
    data class State(val automatic: Map<EnvironmentId, EnvironmentHue>, val chosen: Map<EnvironmentId, EnvironmentHue>) {
        fun hueOf(id: EnvironmentId): EnvironmentHue? = chosen[id] ?: automatic[id]
    }

    /**
     * Gives each new environment (in the given order) the first hue not shown by
     * any other configured environment; when all are used, the least used one.
     */
    fun assign(state: State, configured: List<EnvironmentId>): State {
        if (configured.all { it in state.automatic }) return state
        val automatic = state.automatic.toMutableMap()
        val occurrences = configured.groupingBy { it }.eachCount()
        val counts = IntArray(EnvironmentHue.entries.size)
        for ((id, count) in occurrences) {
            state.hueOf(id)?.let { counts[it.ordinal] += count }
        }
        for ((id, count) in occurrences) {
            if (id in automatic) continue
            val chosen = state.chosen[id]
            // This environment's manual colour does not compete with its own automatic assignment.
            if (chosen != null) counts[chosen.ordinal] -= count
            val assigned = EnvironmentHue.entries.minBy { counts[it.ordinal] }
            automatic[id] = assigned
            counts[(chosen ?: assigned).ordinal] += count
        }
        return state.copy(automatic = automatic)
    }

}
