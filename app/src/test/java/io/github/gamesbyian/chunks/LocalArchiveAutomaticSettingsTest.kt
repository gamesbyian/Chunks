package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.security.MessageDigest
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
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val settings = LocalArchiveAutomaticSettings(context)
    private val token = "fixture-session:1"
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
        assertTrue(settings.setApproved(hash, place, token, true))
        assertTrue(settings.save(enabled))
        val original = requireNotNull(settings.automaticApproval(hash, place, token))
        assertEquals(enabled, original.values)

        assertTrue(settings.save(enabled.copy(enabled = false)))
        assertNull(settings.automaticApproval(hash, place, token))
        assertTrue(settings.save(enabled))
        assertFalse(settings.stillApproved(original))

        val newGrant = requireNotNull(settings.automaticApproval(hash, place, token))
        assertTrue(settings.stillApproved(newGrant))
        assertTrue(settings.save(enabled.copy(early = false)))
        assertTrue(settings.save(enabled))
        assertFalse(settings.stillApproved(newGrant))
    }

    @Test fun withdrawalOnlyRetiresTheApprovedTransferAtItsExactPlace() {
        assertTrue(settings.save(enabled))
        assertTrue(settings.setApproved(hash, place, token, true))
        assertTrue(settings.setApproved(hash, otherPlace, token, true))
        assertNull(settings.automaticApproval("b".repeat(40), place, token))
        assertNull(settings.automaticApproval(hash, "/archive-test/moved", token))
        val original = requireNotNull(settings.automaticApproval(hash, place, token))
        val unrelated = requireNotNull(settings.automaticApproval(hash, otherPlace, token))

        assertTrue(settings.setApproved(hash, place, token, false))
        assertNull(settings.automaticApproval(hash, place, token))
        assertTrue(settings.setApproved(hash, place, token, true))
        val newGrant = requireNotNull(settings.automaticApproval(hash, place, token))
        assertFalse(settings.stillApproved(original))
        assertTrue(settings.stillApproved(unrelated))
        assertTrue(settings.stillApproved(newGrant))
    }
    @Test fun legacySavedApprovalAndSamePathReregistrationRequireAReviewOfTheNewNativeJob() {
        val legacyScope = MessageDigest.getInstance("SHA-256").digest("$hash\u0000$place".toByteArray())
            .joinToString("") { "%02x".format(it) }
        assertTrue(context.getSharedPreferences("local-archive-automatic", Context.MODE_PRIVATE).edit()
            .putStringSet("approved-transfer-and-save-location", setOf(legacyScope)).commit())
        assertTrue(settings.save(enabled))
        val replacement = "fixture-session:2"
        assertNull(settings.automaticApproval(hash, place, replacement))
        assertTrue(settings.setApproved(hash, place, token, true))
        val old = requireNotNull(settings.automaticApproval(hash, place, token))
        assertNull(settings.automaticApproval(hash, place, replacement))
        assertTrue(settings.setApproved(hash, place, replacement, true))
        assertFalse(settings.stillApproved(old))
        assertNull(settings.automaticApproval(hash, place, token))
        assertTrue(settings.setApproved(hash, place, token, false))
        assertTrue(settings.approved(hash, place, replacement))
        assertTrue(settings.setApproved(hash, place, replacement, false))
    }
}
