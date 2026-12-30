package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalDhtPreferenceTransactionTest {
    @Test fun noRunningEnginePersistsFuturePreferenceWithoutStartingNetwork() {
        val saved = mutableListOf<Boolean>()
        assertTrue(saveAfterLocalReadback(
            requested = true, applyToRunningEngine = null,
            savePreference = { saved += true; true }))
        assertEquals(listOf(true), saved)
    }

    @Test fun failedNativeReadbackNeverPersistsMisleadingDhtChoice() {
        var persisted = false
        assertFalse(saveAfterLocalReadback(
            requested = true,
            applyToRunningEngine = { false },
            savePreference = { persisted = true; true }))
        assertFalse(persisted)
    }

    @Test fun nativeStopMustBeConfirmedBeforeRecordingDhtDisabled() {
        var persisted = false
        assertFalse(saveAfterLocalReadback(
            requested = false,
            applyToRunningEngine = { true },
            savePreference = { persisted = true; true }))
        assertFalse(persisted)
    }

    @Test fun successfulNativeReadbackPrecedesPreferenceCommit() {
        val calls = mutableListOf<String>()
        assertTrue(saveAfterLocalReadback(
            requested = false,
            applyToRunningEngine = { calls += "native"; false },
            savePreference = { calls += "persist"; true }))
        assertEquals(listOf("native", "persist"), calls)
    }

    @Test fun failedPersistenceMustNotClaimAConfirmedChoice() {
        assertFalse(saveAfterLocalReadback(
            requested = true,
            applyToRunningEngine = { true },
            savePreference = { false }))
    }

    @Test fun nativeExceptionDoesNotPersistThePreference() {
        var persisted = false
        try {
            saveAfterLocalReadback(
                requested = true,
                applyToRunningEngine = { throw IllegalStateException("Native read unavailable") },
                savePreference = { persisted = true; true })
            org.junit.Assert.fail("Native failure must propagate for UI uncertainty")
        } catch (_: IllegalStateException) { }
        assertFalse(persisted)
    }
}
