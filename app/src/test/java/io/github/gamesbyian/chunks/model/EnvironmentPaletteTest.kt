package io.github.gamesbyian.chunks.model

import androidx.compose.ui.graphics.Color
import io.github.gamesbyian.chunks.contrast
import org.junit.Assert.*
import org.junit.Test

class EnvironmentPaletteTest {
    private val local = EnvironmentId("local")
    private fun server(c: Char) = EnvironmentId(c.toString().repeat(64))
    private val empty = EnvironmentPalette.State(emptyMap(), emptyMap())

    @Test fun automaticColoursAvoidRepeatsAndExcludeBlackAndWhite() {
        val ids = listOf(local) + "abcdefgh".map(::server)
        val state = EnvironmentPalette.assign(empty, ids)
        assertEquals(ids.size, state.automatic.values.toSet().size)
        assertEquals(EnvironmentHue.CYAN, state.hueOf(local))
        for (hue in EnvironmentHue.entries) {
            assertNotEquals(0xFF000000, hue.argb)
            assertNotEquals(0xFFFFFFFF, hue.argb)
        }
        // A tenth environment must reuse a hue, choosing the least used one.
        val tenth = EnvironmentPalette.assign(state, ids + server('i'))
        assertNotNull(tenth.hueOf(server('i')))
    }

    @Test fun coloursSurviveReorderRemovalAndReturn() {
        val a = server('a'); val b = server('b')
        val first = EnvironmentPalette.assign(empty, listOf(local, a, b))
        val reordered = EnvironmentPalette.assign(first, listOf(b, a, local))
        assertEquals(first.automatic, reordered.automatic)
        // b disabled then re-enabled: same identity keeps its colour.
        val back = EnvironmentPalette.assign(EnvironmentPalette.assign(first, listOf(local, a)), listOf(local, a, b))
        assertEquals(first.hueOf(b), back.hueOf(b))
        // A brand-new identity does not inherit a removed one's colour by identity.
        assertNull(first.hueOf(server('c')))
    }

    @Test fun userChoiceOverridesAndMayRepeatThenRestoresAutomatic() {
        val a = server('a')
        val auto = EnvironmentPalette.assign(empty, listOf(local, a))
        val chosen = auto.copy(chosen = mapOf(a to EnvironmentHue.CYAN))
        assertEquals(EnvironmentHue.CYAN, chosen.hueOf(a))
        assertEquals(EnvironmentHue.CYAN, chosen.hueOf(local))
        assertEquals(auto.hueOf(a), chosen.copy(chosen = emptyMap()).hueOf(a))
        // New environments avoid the chosen hue too.
        val c = server('c')
        val next = EnvironmentPalette.assign(chosen, listOf(local, a, c))
        assertNotEquals(EnvironmentHue.CYAN, next.hueOf(c))
    }

    @Test fun automaticAssignmentExcludesAllOccurrencesOfItsOwnManualColour() {
        val a = server('a')
        val b = server('b')
        val previous = empty.copy(chosen = mapOf(a to EnvironmentHue.CYAN))

        val assigned = EnvironmentPalette.assign(previous, listOf(a, b, a))

        assertEquals(EnvironmentHue.CYAN, assigned.automatic[a])
        assertEquals(EnvironmentHue.BLUE, assigned.automatic[b])
        assertSame(assigned, EnvironmentPalette.assign(assigned, listOf(b, a, a)))
    }

    @Test fun displayContrastMatchesReferenceEndpoints() {
        assertEquals(21f, contrast(Color.Black, Color.White), 0.01f)
        assertEquals(1f, contrast(Color(0xFF3B82FF), Color(0xFF3B82FF)), 0.01f)
    }
}
