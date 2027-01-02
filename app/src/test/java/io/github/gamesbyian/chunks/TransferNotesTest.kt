package io.github.gamesbyian.chunks

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider
import io.github.gamesbyian.chunks.exports.shareReviewedPrivateDocument
import io.github.gamesbyian.chunks.exports.publishOwnedExportFixture
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import java.security.MessageDigest
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h1200dp-xxhdpi")
class TransferNotesTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val hash = "a".repeat(40)
    private val remote = "https://test.invalid/RPC2\u0000account"
    private val local = TransferCollectionStore.LOCAL_ENGINE_SCOPE

    @Test fun aMixedClientCollectionOnlyAddsTheReviewedMemberships() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TransferCollectionStore(context)
        val hash = "a".repeat(40)
        val owners = listOf(CollectionMembershipOwner("first-account", hash), CollectionMembershipOwner("second-account", hash))
        assertFalse(store.addBatch(owners, "Shared selection") { false })
        assertTrue(store.forTransfer("first-account", hash).isEmpty())
        assertTrue(store.addBatch(owners, "Shared selection") { true })
        assertEquals(listOf("Shared selection"), store.forTransfer("first-account", hash))
        assertEquals(listOf("Shared selection"), store.forTransfer("second-account", hash))
        assertTrue(store.forTransfer("unselected-account", hash).isEmpty())
    }

    @Test fun hybridPrivateRecordsNeverReadOrExportThroughAnAliasOrAnotherAccount() {
        val v2 = "b".repeat(64)
        val pair = TorrentIdentity(hash, v2).encode()
        val notes = TransferNotesStore(context)
        val outcomes = TransferOutcomeStore(context)
        val annotations = listOf(TransferAnnotation("Episode", AnnotationType.INTEGER, "42"))
        val receipt = OutcomeReceipt(7, OutcomeEvidenceSource.LOCAL_ENGINE)
        val outcome = TransferOutcome(5, 9, receipt)
        val scope = local + "-hybrid"
        assertEquals(TransferNotesStore.SaveStatus.VERIFIED, notes.save(scope, hash, "", "Legacy").status)
        assertEquals("", notes.read(scope, pair).text)
        assertEquals(TransferNotesStore.SaveStatus.VERIFIED, notes.save(scope, pair, "", "Pair").status)
        assertEquals(TransferNotesStore.SaveStatus.VERIFIED, notes.saveAnnotations(scope, pair, emptyList(), annotations).status)
        assertEquals(TransferOutcomeStore.SaveStatus.VERIFIED, outcomes.save(scope, pair, null, outcome).status)
        assertTrue(notes.setSharingAllowed(scope, true))
        assertTrue(notes.setAnnotationExportAllowed(scope, true))
        val memberships = TransferCollectionStore(context)
        assertTrue(memberships.addBatch(scope, listOf(pair, "e".repeat(40)), "Selected"))
        assertFalse(memberships.addBatch(scope, listOf(pair, pair), "Duplicate"))
        assertFalse(memberships.addBatch(scope, listOf(pair, "1:$hash:"), "Invalid"))
        assertEquals(listOf("Selected"), TransferCollectionStore(context).forTransfer(scope, pair))
        val changes = TransferObservationHistoryStore(context)
        val speeds = TransferSpeedHistoryStore(context)
        val history = requireNotNull(changes.edit(scope, pair, null, TransferObservationHistoryStore.Edit.ENABLE))
        val speed = requireNotNull(speeds.edit(scope, pair, null, TransferSpeedHistoryStore.Edit.ENABLE) { true })
        val interval = java.util.UUID.randomUUID()
        assertTrue(changes.confirmsReview(scope, pair, history))
        assertEquals(speed, speeds.observe(scope, pair, null, interval) { true })
        val fresh = TransferNotesStore(context)
        assertArrayEquals("Pair".toByteArray(), fresh.reviewedShareBytes(scope, pair, "Pair"))
        assertEquals(annotations, fresh.readAnnotations(scope, pair).values)
        assertTrue(fresh.reviewedAnnotations(scope, pair, annotations) != null)
        assertEquals(receipt, TransferOutcomeStore(context).reviewReceipt(scope, pair, receipt)?.receipt)
        val otherPairs = listOf(TorrentIdentity(hash, "c".repeat(64)), TorrentIdentity("d".repeat(40), v2))
        for (other in listOf(hash, v2) + otherPairs.map { it.encode() }) {
            assertNull(fresh.reviewedShareBytes(scope, other, "Pair"))
            assertNull(fresh.reviewedAnnotations(scope, other, annotations))
            assertNull(outcomes.reviewReceipt(scope, other, receipt))
            assertTrue(memberships.forTransfer(scope, other).isEmpty())
            assertFalse(changes.confirmsReview(scope, other, history))
            assertNull(speeds.observe(scope, other, null, interval) { true })
        }
        assertEquals("Legacy", fresh.read(scope, hash.uppercase()).text)
        assertEquals("", fresh.read(remote, pair).text)
        assertNull(outcomes.read(remote, pair).outcome)
    }

    @Test fun canonicalDetailsRekeysPrivateDraftWhenOnlyTheHybridSecondDigestChanges() {
        fun detail(digit: String): io.github.gamesbyian.chunks.model.UnifiedTransferDetail {
            val key = UnifiedTransferKey.verified(EnvironmentSnapshots.LOCAL, TorrentIdentity(hash, digit.repeat(64)))
            return UnifiedTransferDetails.resolve(key,
                listOf(EnvironmentTransferSnapshot(key.environment, EnvironmentAvailability.LIVE, true, 100L,
                    listOf(UnifiedTransferObservation(key, "Sample", "Sample", 100L, 500_000, false,
                        0L, 0L, null)))), null, 110L)
        }
        val first = detail("b")
        val second = detail("c")
        assertFalse(first.key.storedIdentity() == second.key.storedIdentity())
        val selected = mutableStateOf(first)
        val notes = TransferNotesStore(context)
        notes.save(local, first.key.storedIdentity(), "", "First record")
        notes.save(local, second.key.storedIdentity(), "", "Second record")
        rule.setContent {
            ChunksTheme {
                UnifiedTransferDetailPanel(selected.value, "Local test", onBack = {}, privateOwnerScope = local)
            }
        }
        DetailsActions.section(rule, DetailsSection.NOTES)
        waitText("First record")
        rule.onNodeWithText("Edit private note").performScrollTo().performClick()
        rule.onNodeWithTag("private-transfer-note-input").performScrollTo().performTextInput(" draft")
        rule.runOnIdle { selected.value = second }
        DetailsActions.section(rule, DetailsSection.NOTES)
        waitText("Second record")
        rule.onNodeWithTag("private-transfer-note-input").assertDoesNotExist()
        rule.onNodeWithText("First record", substring = true).assertDoesNotExist()
        assertEquals("First record", notes.read(local, first.key.storedIdentity()).text)
        assertEquals("", notes.read(local, hash).text)
    }

    @Test fun notesPersistAndConflictingEditsCannotOverwriteAnotherSavedNote() {
        val first = TransferNotesStore(context)
        val second = TransferNotesStore(context)
        assertEquals("", first.read(remote, hash).text)
        assertEquals(TransferNotesStore.SaveStatus.VERIFIED,
            first.save(remote, hash, "", "Original\nSecond line").status)
        assertEquals("Original\nSecond line", second.read(remote, hash.uppercase()).text)
        assertEquals("", second.read(remote + " ", hash).text)
        assertEquals("", second.read(local, hash).text)
        assertEquals("", second.read(remote, "b".repeat(40)).text)
        assertEquals(TransferNotesStore.SaveStatus.CONFLICT,
            second.save(remote, hash, "", "Stale editor").status)
        assertEquals("Original\nSecond line", first.read(remote, hash).text)
        assertEquals(TransferNotesStore.SaveStatus.VERIFIED,
            second.save(remote, hash, "Original\nSecond line", "").status)
        assertEquals("", TransferNotesStore(context).read(remote, hash).text)
    }

    @Test fun typedAnnotationsAndReviewedExportsStayOnTheExactClientAndTransfer() {
        val first = TransferNotesStore(context)
        val second = TransferNotesStore(context)
        val annotations = listOf(
            TransferAnnotation("Title", AnnotationType.TEXT, "Cafe\u0301 雪"),
            TransferAnnotation("Episode", AnnotationType.INTEGER, "42"),
            TransferAnnotation("Reviewed", AnnotationType.FLAG, "true"),
            TransferAnnotation("Date", AnnotationType.DATE, "2028-02-29")
        )
        assertEquals(TransferNotesStore.SaveStatus.VERIFIED, first.save(remote, hash, "", "Separate note").status)
        assertEquals(TransferNotesStore.SaveStatus.VERIFIED, first.saveAnnotations(remote, hash, emptyList(), annotations).status)
        assertEquals(annotations, second.readAnnotations(remote, hash.uppercase()).values)
        assertTrue(second.readAnnotations(remote + "-other", hash).values.isEmpty())
        assertTrue(second.readAnnotations(remote, "b".repeat(40)).values.isEmpty())
        assertEquals("Separate note", second.read(remote, hash).text)
        val stale = second.saveAnnotations(remote, hash, emptyList(), annotations.take(1))
        assertEquals(TransferNotesStore.SaveStatus.CONFLICT, stale.status)
        assertEquals(TransferNotesStore.Annotations(annotations, writeUnverified = false), stale.observed)
        assertEquals(TransferNotesStore.SaveStatus.CONFLICT,
            second.saveAnnotations(remote, hash, annotations, emptyList()) { false }.status)

        assertTrue(first.setSharingAllowed(remote, true))
        assertNull(first.reviewedAnnotations(remote, hash, annotations))
        assertTrue(first.setAnnotationExportAllowed(remote, true))
        assertFalse(second.annotationExportAllowed(local))
        assertFalse(second.annotationExportAllowed(remote + "-other"))
        val (wire, revision) = requireNotNull(second.reviewedAnnotations(remote, hash, annotations))
        val data = org.json.JSONObject(wire)
        val rows = data.getJSONArray("annotations")
        assertEquals(1, data.getInt("version"))
        assertEquals("Cafe\u0301 雪", rows.getJSONObject(0).getString("value"))
        assertEquals(42, rows.getJSONObject(1).get("value"))
        assertEquals(true, rows.getJSONObject(2).get("value"))
        assertEquals("2028-02-29", rows.getJSONObject(3).getString("value"))
        assertFalse(wire.contains(hash))
        assertFalse(wire.contains(remote))
        assertFalse(wire.contains("Separate note"))

        assertTrue(first.setAnnotationExportAllowed(remote, false))
        assertNull(second.reviewedAnnotations(remote, hash, annotations))
        assertTrue(TransferNotesStore.exportRevision.value > revision)
        assertTrue(first.sharingAllowed(remote))
        assertEquals(TransferNotesStore.SaveStatus.VERIFIED, first.saveAnnotations(remote, hash, annotations, emptyList()).status)
        assertTrue(second.readAnnotations(remote, hash).values.isEmpty())
        assertEquals("Separate note", second.read(remote, hash).text)
    }

    @Test fun annotationValidationRejectsAmbiguousNamesAndInvalidScalars() {
        assertNull(TransferAnnotation.draft("Day", AnnotationType.DATE, "2026-02-29"))
        assertNull(TransferAnnotation.draft("Flag", AnnotationType.FLAG, "yes"))
        assertNull(TransferAnnotation.draft("Count", AnnotationType.INTEGER, "9223372036854775808"))
        assertNull(TransferAnnotation.draft("Name", AnnotationType.TEXT, "line\nbreak"))
        val one = requireNotNull(TransferAnnotation.draft("Count", AnnotationType.INTEGER, "0042"))
        assertEquals("42", one.value)
        assertFalse(TransferAnnotation.accepts(listOf(one, one.copy(name = "count"))))
        try {
            TransferAnnotation.decode("""{"version":1,"annotations":[{"name":"Count","type":"INTEGER","value":"42"}]}""")
            fail("A text value cannot masquerade as a whole number")
        } catch (_: IllegalStateException) { }
    }

    @Test fun permissionIsPerExactClientAndShareRequiresTheUnchangedSavedNote() {
        val store = TransferNotesStore(context)
        val text = "Private observation – first line\nSecond line"
        assertEquals(TransferNotesStore.SaveStatus.VERIFIED, store.save(remote, hash, "", text).status)
        assertNull(store.reviewedShareBytes(remote, hash, text))
        assertTrue(store.setSharingAllowed(remote, true))
        assertFalse(store.sharingAllowed(local))
        assertFalse(store.sharingAllowed(remote + "-other"))
        assertTrue(TransferNotesStore(context).sharingAllowed(remote))
        assertArrayEquals(text.toByteArray(), store.reviewedShareBytes(remote, hash.uppercase(), text))
        assertNull(store.reviewedShareBytes(remote, "b".repeat(40), text))
        assertEquals(TransferNotesStore.SaveStatus.VERIFIED, store.save(remote, hash, text, "Edited").status)
        assertNull(store.reviewedShareBytes(remote, hash, text))
        assertTrue(store.setSharingAllowed(remote, false))
        assertNull(store.reviewedShareBytes(remote, hash, "Edited"))
        assertEquals("Edited", store.read(remote, hash).text)
    }

    @Test fun privateNoteShareOpensChooserOnlyAfterExplicitReviewWithReadOnlyExactText() {
        val store = TransferNotesStore(context)
        val note = "One deliberately supplied note\nwith a second line."
        assertEquals(TransferNotesStore.SaveStatus.VERIFIED, store.save(remote, hash, "", note).status)
        val app = shadowOf(context as Application)
        rule.setContent { ChunksTheme { TransferNotesSection(remote, hash) } }
        waitText("Allow note sharing for this client")
        rule.onNodeWithText("Review note sharing…").assertDoesNotExist()
        rule.onNodeWithText("Allow note sharing for this client").performClick()
        waitText("Review note sharing…")
        rule.onNodeWithText("Review note sharing…").performClick()
        rule.onNodeWithText("Share this saved text with the app you choose.").assertExists()
        assertNull(app.peekNextStartedActivity())
        rule.onNodeWithText("Cancel sharing").performClick()
        assertNull(app.peekNextStartedActivity())
        rule.onNodeWithText("Review note sharing…").performClick()
        assertTrue(store.setSharingAllowed(remote, false))
        rule.onNodeWithText("Choose app to share note").performClick()
        waitText("The note or sharing permission changed. Review the saved note again.")
        assertNull(app.peekNextStartedActivity())
        rule.onNodeWithText("Allow note sharing for this client").performClick()
        waitText("Review note sharing…")
        rule.onNodeWithText("Review note sharing…").performClick()
        rule.onNodeWithText("Choose app to share note").performClick()
        rule.waitUntil(10_000) { app.peekNextStartedActivity() != null }
        val chooser = requireNotNull(app.nextStartedActivity)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val share = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, share.action)
        assertEquals("text/plain", share.type)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION,
            share.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
        val uri = requireNotNull(share.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(OwnedDiagnosticExportProvider.authority(context), uri.authority)
        assertEquals(uri, share.clipData?.getItemAt(0)?.uri)
        assertArrayEquals(note.toByteArray(), File(OwnedDiagnosticExportProvider.folder(context),
            requireNotNull(uri.lastPathSegment)).readBytes())
        assertEquals(note, store.read(remote, hash).text)
        store.setSharingAllowed(remote, false)
    }

    @Test fun privateNoteClipboardChecksGrantReviewFocusAndDispatchRevocation() {
        val store = TransferNotesStore(context)
        val note = "  café / 第一行\nexact second line  "
        assertEquals(TransferNotesStore.SaveStatus.VERIFIED, store.save(remote, hash, "", note).status)
        val authorized = mutableStateOf(true)
        val native = context.getSystemService(ClipboardManager::class.java)
        val clipboardReview = "Review note copying…"
        val fullCopy = "Copy full note"
        rule.setContent {
            ChunksTheme { TransferNotesSection(remote, hash, DetailCopyOwner(hash) { authorized.value }) }
        }
        waitText("Allow note sharing for this client")
        rule.onNodeWithText(clipboardReview).assertDoesNotExist()
        rule.onNodeWithText("Allow note sharing for this client").performClick()
        waitText(clipboardReview)
        rule.onNodeWithText(clipboardReview).performClick()
        waitText(fullCopy)
        rule.onNodeWithText(fullCopy).performClick()
        rule.runOnIdle {
            assertEquals(note, native.primaryClip?.getItemAt(0)?.text?.toString())
            assertTrue(native.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
            native.setPrimaryClip(ClipData.newPlainText("Test", "unchanged"))
            authorized.value = false
        }
        rule.onNodeWithText(fullCopy).performClick()
        rule.runOnIdle {
            assertEquals("unchanged", native.primaryClip?.getItemAt(0)?.text?.toString())
            authorized.value = true
        }
        assertTrue(store.setSharingAllowed(remote, false))
        waitText("The note or sharing permission changed. Review the saved note again.")
        rule.onNodeWithText(fullCopy).assertDoesNotExist()
        assertEquals(note, store.read(remote, hash).text)
        assertEquals("unchanged", native.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test fun discardsOnlyThePendingNoteWhenPublicationLosesConsentOrHandoff() = runBlocking {
        val store = TransferNotesStore(context)
        val note = "Exact previously reviewed private text"
        assertEquals(TransferNotesStore.SaveStatus.VERIFIED, store.save(remote, hash, "", note).status)
        val folder = OwnedDiagnosticExportProvider.folder(context)
        val canaryUri = publishOwnedExportFixture(context, "earlier-share.txt", byteArrayOf(1, 2))
        val canary = File(folder, requireNotNull(canaryUri.lastPathSegment))
        val baseline = requireNotNull(folder.list()).toSet()
        fun prepare(ctx: Context, name: String, bytes: ByteArray) =
            OwnedDiagnosticExportProvider.prepare(ctx, name, bytes)

        assertTrue(store.setSharingAllowed(remote, true))
        assertFalse(shareReviewedTransferNote(context, remote, hash, note, store, prepare = { ctx, name, bytes ->
            prepare(ctx, name, bytes).also { assertTrue(store.setSharingAllowed(remote, false)) }
        }) { fail("Revoked export entered Android handoff") })
        assertEquals(baseline, requireNotNull(folder.list()).toSet())

        assertTrue(store.setSharingAllowed(remote, true))
        val current = java.util.concurrent.atomic.AtomicBoolean(true)
        assertFalse(shareReviewedTransferNote(context, remote, hash, note, store, current = current::get,
            prepare = { ctx, name, bytes -> prepare(ctx, name, bytes).also { current.set(false) } }
        ) { fail("A replaced Details owner entered Android handoff") })
        assertEquals(baseline, requireNotNull(folder.list()).toSet())

        val cancelled = async {
            shareReviewedTransferNote(context, remote, hash, note, store, prepare = { ctx, name, bytes ->
                prepare(ctx, name, bytes).also { cancel() }
            }) { fail("Cancelled export entered Android handoff") }
        }
        try {
            cancelled.await()
            fail("Cancelled publication returned as if completed")
        } catch (_: CancellationException) { }
        assertEquals(baseline, requireNotNull(folder.list()).toSet())

        try {
            shareReviewedTransferNote(context, remote, hash, note, store) { throw IllegalStateException("No receiver") }
            fail("Failed chooser returned as if completed")
        } catch (_: IllegalStateException) { }
        assertEquals(baseline, requireNotNull(folder.list()).toSet())
        assertArrayEquals(byteArrayOf(1, 2), canary.readBytes())
        assertEquals(note, store.read(remote, hash).text)
    }

    @Test fun privateExportChecksTheLiveReviewAfterTheProviderHasPreparedTheFile() = runBlocking {
        val folder = OwnedDiagnosticExportProvider.folder(context)
        val canary = publishOwnedExportFixture(context, "previous-report.txt", byteArrayOf(1, 2))
        val baseline = requireNotNull(folder.list()).toSet()
        val bytes = "Reviewed change report".toByteArray()
        var checked = false
        var encoded = 0
        assertFalse(shareReviewedPrivateDocument(context, "transfer-changes.txt", { encoded++; bytes },
            reviewStillCurrent = { true },
            mayHandoff = {
                assertEquals(1, requireNotNull(folder.list()).toSet().minus(baseline).size)
                checked = true
                false
            }
        ) { fail("A retired review entered the Android chooser") })
        assertTrue(checked)
        assertEquals(1, encoded)
        assertEquals(baseline, requireNotNull(folder.list()).toSet())
        assertArrayEquals(byteArrayOf(1, 2), File(folder, requireNotNull(canary.lastPathSegment)).readBytes())
    }

    @Test fun corruptNotesAreNotSilentlyClearedOrOverwritten() {
        val scope = remote + "-corrupt"
        val prefKey = "note_" + MessageDigest.getInstance("SHA-256")
            .digest((scope + "\u0000" + hash.uppercase(java.util.Locale.ROOT)).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val prefs = context.getSharedPreferences("chunks_private_transfer_notes_v1", android.content.Context.MODE_PRIVATE)
        val store = TransferNotesStore(context)
        try {
            assertTrue(prefs.edit().putInt(prefKey, 9).commit())
            try {
                store.read(scope, hash)
                fail("Malformed note must be unavailable")
            } catch (_: ClassCastException) {
                // Expected: wrong type is not an absent note.
            }
            try {
                store.save(scope, hash, "", "Do not replace")
                fail("Malformed note must not become a writable empty note")
            } catch (_: ClassCastException) {
                // Expected: original data is retained.
            }
            assertEquals(9, prefs.getInt(prefKey, 0))
            val oversized = "x".repeat(TransferNotesStore.MAX_LENGTH + 1)
            assertTrue(prefs.edit().putString(prefKey, oversized).commit())
            try {
                store.read(scope, hash)
                fail("Oversized stored note must be unavailable")
            } catch (_: IllegalStateException) {
                // Expected.
            }
            try {
                store.save(scope, hash, "", "Do not replace")
                fail("Oversized stored note must not become a writable empty note")
            } catch (_: IllegalStateException) {
                // Expected.
            }
            assertEquals(oversized, prefs.getString(prefKey, null))
        } finally {
            prefs.edit().remove(prefKey).commit()
        }
    }

    @Test fun failedCommitCannotBecomeVerifiedFromTheProcessCacheOrSameValueShortcut() {
        val scope = remote + "-uncertain"
        val prefs = context.getSharedPreferences("chunks_private_transfer_notes_v1", Context.MODE_PRIVATE)
        var reportFailure = true
        var commitCount = 0
        val injected = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                check(name == "chunks_private_transfer_notes_v1")
                return object : SharedPreferences by prefs {
                    override fun edit(): SharedPreferences.Editor {
                        val delegate = prefs.edit()
                        return object : SharedPreferences.Editor by delegate {
                            override fun commit(): Boolean {
                                commitCount++
                                assertTrue(delegate.commit())
                                return !reportFailure
                            }
                        }
                    }
                }
            }
        }
        val writer = TransferNotesStore(injected)
        val reader = TransferNotesStore(context)
        try {
            assertEquals(TransferNotesStore.SaveStatus.UNVERIFIED,
                writer.save(scope, hash, "", "Possibly saved").status)
            assertEquals(TransferNotesStore.Observation("Possibly saved", true), reader.read(scope, hash))
            assertFalse(reader.read(local, hash).writeUnverified)
            assertEquals(TransferNotesStore.SaveStatus.UNVERIFIED,
                writer.save(scope, hash, "Possibly saved", "Possibly saved").status)
            assertEquals(2, commitCount)
            assertTrue(reader.read(scope, hash).writeUnverified)

            reportFailure = false
            assertEquals(TransferNotesStore.SaveStatus.VERIFIED,
                writer.save(scope, hash, "Possibly saved", "Possibly saved").status)
            assertEquals(3, commitCount)
            assertEquals(TransferNotesStore.Observation("Possibly saved", false), reader.read(scope, hash))

            reportFailure = true
            assertEquals(TransferNotesStore.SaveStatus.UNVERIFIED,
                writer.save(scope, hash, "Possibly saved", "").status)
            assertEquals(TransferNotesStore.Observation("", true), reader.read(scope, hash))
            reportFailure = false
            assertEquals(TransferNotesStore.SaveStatus.VERIFIED,
                writer.save(scope, hash, "", "").status)
            assertEquals(5, commitCount)
            assertEquals(TransferNotesStore.Observation("", false), reader.read(scope, hash))
        } finally {
            reportFailure = false
            writer.save(scope, hash, reader.read(scope, hash).text, "")
        }
    }

    private fun waitText(text: String) {
        rule.waitUntil(10_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun canonicalDetailsEditsAndExportsTypedAnnotationsWithCurrentConsent() {
        val key = UnifiedTransferKey.of(EnvironmentId("rtorrent:annotation-test"), hash)
        fun detail(available: Boolean) = UnifiedTransferDetails.resolve(key,
            listOf(EnvironmentTransferSnapshot(key.environment,
                if (available) EnvironmentAvailability.LIVE else EnvironmentAvailability.LOCKED, true, 100L,
                if (available) listOf(UnifiedTransferObservation(key, "Sample", "Sample", 100L, 500_000, false,
                    0L, 0L, null)) else emptyList())), null, 110L)
        val available = mutableStateOf(true)
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val store = TransferNotesStore(context)
        val app = shadowOf(context as Application)
        rule.setContent {
            ChunksTheme {
                UnifiedTransferDetailPanel(detail(available.value), "Remote test", onBack = {},
                    collections = { transfer ->
                        DetailsCollections(remote, transfer.key.infoHash, transfer.displayName,
                            noteCopyOwner = DetailCopyOwner(transfer.key) { available.value })
                    })
            }
        }
        DetailsActions.section(rule, DetailsSection.NOTES)
        waitText("Private annotations…")
        rule.onNodeWithText("Private annotations…").performScrollTo().performClick()
        waitText("Add annotation")
        rule.onNodeWithText("Add annotation").performScrollTo().performClick()
        rule.onNodeWithText("Annotation name").performScrollTo().performTextInput("Episode")
        rule.onNodeWithText("Whole number").performScrollTo().performClick()
        rule.onNodeWithText("Annotation value").performScrollTo().performTextInput("42")
        rule.onNodeWithText("Save annotation").performScrollTo().performClick()
        waitText("Whole number · 42")
        val expected = listOf(TransferAnnotation("Episode", AnnotationType.INTEGER, "42"))
        assertEquals(expected, store.readAnnotations(remote, hash).values)
        assertTrue(store.readAnnotations(local, hash).values.isEmpty())

        val grant = "Allow annotation export for this client"
        val review = "Review annotation export…"
        val copy = "Copy annotation JSON"
        rule.onNodeWithText(review).assertDoesNotExist()
        rule.onNodeWithText(grant).performScrollTo().performClick()
        waitText(review)
        rule.onNodeWithText(review).performScrollTo().performClick()
        waitText(copy)
        assertNull(app.peekNextStartedActivity())
        rule.onNodeWithText(copy).performScrollTo().performClick()
        rule.runOnIdle {
            val actual = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
            assertEquals(TransferAnnotation.export(expected), actual)
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
            clipboard.setPrimaryClip(ClipData.newPlainText("Test", "unchanged"))
        }
        assertTrue(store.setAnnotationExportAllowed(remote, false))
        waitText(grant)
        rule.onNodeWithText(copy).assertDoesNotExist()
        rule.onNodeWithText(review).assertDoesNotExist()
        assertEquals("unchanged", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        assertNull(app.peekNextStartedActivity())

        rule.onNodeWithText(grant).performScrollTo().performClick()
        waitText(review)
        rule.onNodeWithText(review).performScrollTo().performClick()
        waitText("Choose app to share annotations")
        rule.onNodeWithText("Choose app to share annotations").performScrollTo().performClick()
        rule.waitUntil(10_000) { app.peekNextStartedActivity() != null }
        val chooser = requireNotNull(app.nextStartedActivity)
        val share = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertEquals("application/json", share.type)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION,
            share.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        val uri = requireNotNull(share.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(OwnedDiagnosticExportProvider.authority(context), uri.authority)
        assertArrayEquals(TransferAnnotation.export(expected).toByteArray(), File(
            OwnedDiagnosticExportProvider.folder(context), requireNotNull(uri.lastPathSegment)).readBytes())

        rule.runOnIdle { available.value = false }
        rule.onNodeWithText("Private annotations…").assertDoesNotExist()
        rule.onNodeWithText(copy).assertDoesNotExist()
        assertEquals(expected, store.readAnnotations(remote, hash).values)
    }

    @Test fun canonicalDetailsSavesExactNoteAndLockDisposesPrivateDraft() {
        val key = UnifiedTransferKey.of(EnvironmentId("rtorrent:note-test"), hash)
        fun detail(availability: EnvironmentAvailability) = UnifiedTransferDetails.resolve(key,
            listOf(EnvironmentTransferSnapshot(key.environment, availability, true, 100L,
                if (availability == EnvironmentAvailability.LOCKED) emptyList() else listOf(
                    UnifiedTransferObservation(key, "Sample", "Sample", 100L, 500_000, false,
                        0L, 0L, null)))), null, 110L)
        val selected = mutableStateOf(detail(EnvironmentAvailability.LIVE))
        val notes = TransferNotesStore(context)
        try {
            rule.setContent {
                ChunksTheme {
                    UnifiedTransferDetailPanel(selected.value, "Remote test", onBack = {},
                        collections = { transfer -> DetailsCollections(remote, transfer.key.infoHash, transfer.displayName) })
                }
            }
            DetailsActions.section(rule, DetailsSection.NOTES)
            waitText("No private note")
            rule.onNodeWithText("Edit private note").performScrollTo().performClick()
            rule.onNodeWithTag("private-transfer-note-input").performScrollTo().performTextInput("Saved privately")
            rule.onNodeWithText("Save private note").performScrollTo().performClick()
            waitText("Private note saved.")
            rule.onNodeWithText("Private note saved.").performScrollTo()
            rule.onRoot().captureRoboImage("build/chunks-visual/details-private-note-saved-412x1200.png")
            assertEquals("Saved privately", TransferNotesStore(context).read(remote, hash).text)
            assertEquals("", notes.read(local, hash).text)
            rule.onNodeWithText("Edit private note").performScrollTo().performClick()
            rule.onNodeWithTag("private-transfer-note-input").performScrollTo().performTextInput(" unsaved draft")
            rule.onNodeWithText("Save private note").performScrollTo()
            rule.onRoot().captureRoboImage("build/chunks-visual/details-private-note-edit-412x1200.png")
            rule.runOnIdle { selected.value = detail(EnvironmentAvailability.LOCKED) }
            rule.onNodeWithText("Private note").assertDoesNotExist()
            rule.onNodeWithText("Saved privately", substring = true).assertDoesNotExist()
            rule.onNodeWithTag("private-transfer-note-input").assertDoesNotExist()
            rule.runOnIdle { selected.value = detail(EnvironmentAvailability.LIVE) }
            waitText("Saved privately")
            rule.onNodeWithTag("private-transfer-note-input").assertDoesNotExist()
            rule.onNodeWithText("unsaved draft", substring = true).assertDoesNotExist()
            assertEquals("Saved privately", notes.read(remote, hash).text)
        } finally {
            notes.save(remote, hash, notes.read(remote, hash).text, "")
        }
    }
}
