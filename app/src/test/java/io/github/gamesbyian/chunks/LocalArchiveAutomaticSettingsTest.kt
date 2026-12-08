package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalArchiveAutomaticSettingsTest {
    private val settings = LocalArchiveAutomaticSettings(ApplicationProvider.getApplicationContext())
    private val hash = "a".repeat(40)
    private val place = "/archive-test/approved"
    private val otherPlace = "/archive-test/other"
    private val enabled = LocalArchiveAutomaticSettings.Values(enabled = true, early = true)

    @Test fun copiedTimingDistinguishesSavedPreferencesFromAvailableTiming() {
        assertEquals("Local RAR worker · Unavailable\nSaved automatic extraction · On\nSaved early extraction · On\n" +
            "Timing for approved transfers · Unavailable in this build", archiveTimingReport(enabled, false))
        assertTrue(archiveTimingReport(enabled.copy(enabled = false), true).endsWith("Timing for approved transfers · Off"))
        assertTrue(archiveTimingReport(enabled.copy(early = false), true)
            .endsWith("Timing for approved transfers · After the torrent finishes"))
        assertTrue(archiveTimingReport(enabled, true)
            .endsWith("Timing for approved transfers · Before or after the torrent finishes"))
    }

    @Test fun timingChangesRetireEveryInFlightApprovalEvenWhenRestored() {
        assertTrue(settings.setApproved(hash, place, true))
        assertTrue(settings.save(enabled))
        val original = requireNotNull(settings.automaticApproval(hash, place))
        assertEquals(enabled, original.values)

        assertTrue(settings.save(enabled.copy(enabled = false)))
        assertNull(settings.automaticApproval(hash, place))
        assertTrue(settings.save(enabled))
        assertFalse(settings.stillApproved(original))

        val newGrant = requireNotNull(settings.automaticApproval(hash, place))
        assertTrue(settings.stillApproved(newGrant))
        assertTrue(settings.save(enabled.copy(early = false)))
        assertTrue(settings.save(enabled))
        assertFalse(settings.stillApproved(newGrant))
    }

    @Test fun withdrawalOnlyRetiresTheApprovedTransferAtItsExactPlace() {
        assertTrue(settings.save(enabled))
        assertTrue(settings.setApproved(hash, place, true))
        assertTrue(settings.setApproved(hash, otherPlace, true))
        assertNull(settings.automaticApproval("b".repeat(40), place))
        assertNull(settings.automaticApproval(hash, "/archive-test/moved"))
        val original = requireNotNull(settings.automaticApproval(hash, place))
        val unrelated = requireNotNull(settings.automaticApproval(hash, otherPlace))

        assertTrue(settings.setApproved(hash, place, false))
        assertNull(settings.automaticApproval(hash, place))
        assertTrue(settings.setApproved(hash, place, true))
        val newGrant = requireNotNull(settings.automaticApproval(hash, place))
        assertFalse(settings.stillApproved(original))
        assertTrue(settings.stillApproved(unrelated))
        assertTrue(settings.stillApproved(newGrant))
    }
}
