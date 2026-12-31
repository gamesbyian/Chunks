package io.github.gamesbyian.chunks

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import io.github.gamesbyian.chunks.model.SevenZipVolumeReview
import io.github.gamesbyian.chunks.model.TorrentIdentity
import androidx.test.core.app.ApplicationProvider
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    @Test fun globalRevocationRetiresInFlightAndPendingGrantsAcrossPlacesAndFullIdentities() {
        val epoch = settings.revocation
        val hybrid = TorrentIdentity(hash, "f".repeat(64))
        assertTrue(settings.save(enabled))
        assertTrue(settings.setApproved(hash, place, token, true))
        assertTrue(settings.setApproved(hash, otherPlace, token, true, hybrid))
        val first = requireNotNull(settings.automaticApproval(hash, place, token))
        val second = requireNotNull(settings.automaticApproval(hash, otherPlace, token, hybrid))
        LocalArchiveAutomaticSettings(context).revokeAll()
        assertFalse(settings.stillApproved(first))
        assertFalse(settings.stillApproved(second))
        assertFalse(settings.approved(hash, place, token))
        assertFalse(settings.setApproved(hash, otherPlace, token, true, hybrid, epoch))
        assertNull(settings.automaticApproval(hash, otherPlace, token, hybrid))
        assertEquals(enabled, settings.read())
        assertTrue(settings.setApproved(hash, place, token, true))
        assertFalse(settings.stillApproved(first))
        settings.revokeAll()
    }

    @Test fun placeRuleCoversOnlyItsFolderSurvivesRestartAndHonoursOneTransferOff() {
        val rule = LocalArchiveRule.Place(LocalPlaceKind.APP_STORAGE, "/rules/downloads")
        val inside = "/rules/downloads/show"
        assertTrue(settings.save(enabled))
        assertTrue(settings.setRule(rule, true))
        try {
            // A fresh owner stands for the next process: no registration approval exists.
            val fresh = LocalArchiveAutomaticSettings(context)
            val grant = requireNotNull(fresh.automaticApproval(hash, inside, token, recordIdentity = hash))
            assertNotNull(fresh.automaticApproval(hash, inside, "fixture-session:2", recordIdentity = hash))
            assertNull("an unresolved identity", fresh.automaticApproval(hash, inside, token))
            for (other in listOf("/rules/downloads-2", "/rules", "/rules/downloads/../other", "/rules/downloads//x"))
                assertNull(other, fresh.automaticApproval(hash, other, token, recordIdentity = hash))

            assertTrue(settings.setConsent(hash, inside, token, false, null, hash, settings.revocation))
            assertFalse(settings.stillApproved(grant))
            assertNull(fresh.automaticApproval(hash, inside, token, recordIdentity = hash))
            assertTrue(fresh.consent(hash, inside, token, null, hash).excluded)
            val sibling = "b".repeat(40)
            val other = requireNotNull(fresh.automaticApproval(sibling, inside, token, recordIdentity = sibling))
            assertTrue(settings.setConsent(hash, inside, token, true, null, hash, settings.revocation))
            assertNotNull(fresh.automaticApproval(hash, inside, token, recordIdentity = hash))

            assertTrue(settings.setRule(rule, false))
            assertFalse(settings.stillApproved(other))
            assertNull(fresh.automaticApproval(sibling, inside, token, recordIdentity = sibling))
            assertTrue(settings.setRule(rule, true))
            assertFalse("a restored rule never revives a grant", settings.stillApproved(other))
        } finally { assertTrue(settings.revokeAll()) }
        assertEquals(emptyList<LocalArchiveRule>(), settings.rules())
        assertNull(settings.automaticApproval(hash, inside, token, recordIdentity = hash))
    }

    @Test fun collectionRuleFollowsExplicitMembershipAndDamagedRulesGrantNothing() {
        val member = "c".repeat(40)
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val store = TransferCollectionStore(context)
        assertTrue(settings.save(enabled))
        assertTrue(settings.setRule(LocalArchiveRule.Collection("Comics"), true))
        try {
            assertNull(settings.automaticApproval(member, place, token, recordIdentity = member))
            assertTrue(store.add(scope, member, "comics"))
            val grant = requireNotNull(settings.automaticApproval(member, place, token, recordIdentity = member))
            assertTrue(settings.stillApproved(grant))
            assertTrue(store.remove(scope, member, "comics"))
            assertFalse("leaving the collection stops the work", settings.stillApproved(grant))
            assertTrue(store.add(scope, member, "Comics"))
            assertTrue(settings.save(enabled.copy(enabled = false)))
            assertNull(settings.automaticApproval(member, place, token, recordIdentity = member))
            assertTrue(settings.save(enabled))
            assertTrue(context.getSharedPreferences("local-archive-automatic", Context.MODE_PRIVATE).edit()
                .putStringSet("standing-rules", setOf("collection:Comics", "place:app-storage:relative")).commit())
            assertNull(settings.automaticApproval(member, place, token, recordIdentity = member))
        } finally { assertTrue(settings.revokeAll()) }
    }

    @Test fun repeatedRuleObservationsFollowTheExactPersistedSet() {
        val prefs = context.getSharedPreferences("local-archive-automatic", Context.MODE_PRIVATE)
        val local = LocalArchiveRule.Place(LocalPlaceKind.APP_STORAGE, place)
        val replacement = LocalArchiveRule.Place(LocalPlaceKind.APP_STORAGE, otherPlace)
        assertTrue(settings.save(enabled))
        assertTrue(settings.setRule(local, true))
        try {
            val original = settings.rules()
            org.junit.Assert.assertSame(original, LocalArchiveAutomaticSettings(context).rules())
            val grant = requireNotNull(settings.automaticApproval(hash, place, token, recordIdentity = hash))

            assertTrue(prefs.edit().putStringSet("standing-rules", setOf(replacement.encoded)).commit())
            assertEquals(listOf(replacement), settings.rules())
            assertFalse(settings.stillApproved(grant))
            assertTrue(prefs.edit().putString("standing-rules", "damaged").commit())
            assertEquals(emptyList<LocalArchiveRule>(), settings.rules())
        } finally { assertTrue(settings.revokeAll()) }
    }

    @Test fun anUnconfirmedExclusionRemovalDoesNotReenableTheStandingRule() {
        val prefs = context.getSharedPreferences("local-archive-automatic", Context.MODE_PRIVATE)
        val refusing = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                object : SharedPreferences by prefs {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = prefs.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putStringSet(key: String, values: MutableSet<String>?) = apply {
                                editor.putStringSet(key, values)
                            }

                            override fun commit(): Boolean {
                                editor.commit()
                                return false
                            }
                        }
                    }
                }
        }
        assertTrue(settings.save(enabled))
        assertTrue(settings.setRule(LocalArchiveRule.Place(LocalPlaceKind.APP_STORAGE, place), true))
        assertTrue(settings.setConsent(hash, place, token, false, null, hash, settings.revocation))
        val unconfirmed = LocalArchiveAutomaticSettings(refusing)
        try {
            assertFalse(unconfirmed.setConsent(hash, place, token, true, null, hash, settings.revocation))
            assertTrue(prefs.getStringSet("standing-rule-exclusions", null).orEmpty().isEmpty())
            assertTrue(settings.consent(hash, place, token, null, hash).excluded)
            assertNull(settings.automaticApproval(hash, place, token, recordIdentity = hash))
            val sibling = "b".repeat(40)
            assertNotNull(settings.automaticApproval(sibling, place, token, recordIdentity = sibling))
            assertTrue(settings.setConsent(hash, place, token, true, null, hash, settings.revocation))
            assertNotNull(settings.automaticApproval(hash, place, token, recordIdentity = hash))
        } finally { assertTrue(settings.revokeAll()) }
    }

    @Test fun unreadableExclusionsRetireRuleGrantsAndKeepExactDirectConsentSeparate() {
        val prefs = context.getSharedPreferences("local-archive-automatic", Context.MODE_PRIVATE)
        assertTrue(settings.save(enabled))
        assertTrue(settings.setRule(LocalArchiveRule.Place(LocalPlaceKind.APP_STORAGE, place), true))
        try {
            val grant = requireNotNull(settings.automaticApproval(hash, place, token, recordIdentity = hash))
            assertTrue(prefs.edit().putString("standing-rule-exclusions", "damaged").commit())
            assertFalse(settings.stillApproved(grant))
            assertNull(settings.automaticApproval(hash, place, token, recordIdentity = hash))
            assertTrue(settings.setApproved(hash, place, token, true))
            assertNotNull(settings.automaticApproval(hash, place, token, recordIdentity = hash))
            assertTrue(prefs.edit().remove("standing-rule-exclusions").commit())
            assertFalse(settings.stillApproved(grant))
        } finally { assertTrue(settings.revokeAll()) }
    }

    @Test fun copiedTimingDistinguishesSavedPreferencesFromAvailableTiming() {
        assertEquals("Local RAR worker · Unavailable\nSaved automatic extraction · On\nSaved early extraction · On\n" +
            "Saved extraction of ZIPs inside other archives · Off\n" +
            "Saved extraction of RAR and 7z inside other archives · Off\n" +
            "Timing for approved transfers · Before or after the torrent finishes", archiveTimingReport(enabled, false))
        assertTrue(archiveTimingReport(enabled.copy(enabled = false), true).endsWith("Timing for approved transfers · Off"))
        assertTrue(archiveTimingReport(enabled.copy(early = false), true)
            .endsWith("Timing for approved transfers · After the torrent finishes"))
        assertFalse("off until chosen", settings.read().nested)
        assertTrue(settings.save(enabled.copy(nested = true)))
        assertTrue(LocalArchiveAutomaticSettings(context).read().nested)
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

    @Test fun sevenZipReceiptsKeepThePreviousExactUtf8Framing() {
        val packageContext = object : ContextWrapper(context) {
            override fun getPackageName() = "io.github.gamesbyian.chunks"
        }
        val group = SevenZipVolumeReview.Group("series.7z", listOf(
            LocalTransferFile(0, "Series.7z.001", 1L, 1L, true),
            LocalTransferFile(3, "Series.7z.002", 1L, 1L, true)
        ), consecutive = true)
        val review = LocalSevenZipInventory.Review("f".repeat(40), token, "/storage/東京", listOf(group))
        val member = LocalArchiveOutputManifest.Member("season/Épisode.srt", 123, "a".repeat(64))

        assertEquals("b979233b02ec9446f1cda6a9a199c38d",
            LocalSevenZipDownloadsPublication.operationId(packageContext, review, group, member,
                listOf("b".repeat(64), "c".repeat(64))))
    }

    @Test fun oneLocatorDoesNotShareConsentOrCompletedOperations() {
        val original = TorrentIdentity(null, hash + "1".repeat(24))
        val collision = original.copy(v2 = hash + "2".repeat(24))
        val hybrid = original.copy(v1 = hash)
        val folder = "/archive-test/full"
        assertTrue(settings.save(enabled))
        assertTrue(settings.setApproved(hash, folder, token, true, original))
        try {
            val approval = requireNotNull(settings.automaticApproval(hash, folder, token, original))
            val files = listOf(LocalTransferFile(0, "volume.rar", 123L, 123L, true))
            val candidates = requireNotNull(RarVolumeCandidates.identify(files))
            fun operation(full: TorrentIdentity?) = LocalRarDownloadsExtraction.operationId(context,
                LocalArchiveInventory.Review(hash, token, folder, 1_000_000, true, candidates, full),
                candidates.single(), listOf("e".repeat(64)))
            val owners = listOf(null, collision, hybrid)
            for (other in owners) {
                assertNull(settings.automaticApproval(hash, folder, token, other))
                assertTrue(settings.setApproved(hash, folder, token, false, other))
                assertTrue(settings.stillApproved(approval))
            }
            assertEquals(4, (owners + original).map(::operation).distinct().size)
        } finally {
            assertTrue(settings.setApproved(hash, folder, token, false, original))
        }
    }
}
