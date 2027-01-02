package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.localRecordIdentity
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class DurableDownloadNoticesTest {
    private val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
    private val store = DurableDownloadNotices
    private val downloading = LocalTransferStatus(
        infoHash = "a".repeat(40), name = "Fixture", state = LocalTransferState.DOWNLOADING,
        stopped = false, progressPpm = 100_000, wantedBytes = 100, doneBytes = 10,
        payloadDownloadedBytes = 10, payloadUploadedBytes = 0, peers = 1, savePath = "/fixture",
        error = null, nativeReviewToken = "native-generation"
    )
    private val complete = downloading.copy(
        state = LocalTransferState.SEEDING, doneBytes = 100, progressPpm = 1_000_000
    )

    private fun enable(offer: Boolean = false, ratio: Int? = null, upload: Int? = null, either: Boolean = false) {
        val selection = LocalCompletionTemplates.Selection(LocalCompletionWatches.key(downloading), 100, listOf(0))
        val template = requireNotNull(LocalCompletionTemplates.saveSelection(context, emptyList(),
            LocalCompletionWatches.Rule.DEFAULT.copy(offerHandoff = offer), selection)).single()
        val evidence = LocalCompletionObservation(downloading, listOf(0), false)
        assertFalse(store.enable(context, template, evidence, ratioPercent = ratio, uploadedMiB = upload, either = either) { false })
        assertTrue(store.enable(context, template, evidence, ratioPercent = ratio, uploadedMiB = upload, either = either) { true })
        assertFalse(store.enable(context, template, evidence, ratioPercent = ratio, uploadedMiB = upload, either = either) { true })
    }

    @Test fun fileMilestoneNeedsFreshPieceEvidenceButCanPrecedeWholeDownload() {
        val key = LocalCompletionWatches.key(downloading)
        val selection = LocalCompletionTemplates.Selection(key, 100, listOf(0, 1, 2))
        val template = requireNotNull(LocalCompletionTemplates.saveSelection(context, emptyList(),
            LocalCompletionWatches.Rule.DEFAULT, selection)).single()
        val initial = LocalCompletionObservation(downloading, listOf(0, 1, 2), false, 2, 0)
        assertFalse(store.enable(context, template, initial, fileCount = 3) { true })
        assertFalse(store.enable(context, template, initial.copy(verifiedNonempty = 1), fileCount = 1) { true })
        assertTrue(store.enable(context, template, initial, fileCount = 1) { true })
        assertTrue(store.enable(context, template, initial) { true })
        val entry = store.read(context)!!.single { it.fileCount == 1 }
        assertFalse(store.revise(context, entry, entry.rule.copy(offerHandoff = true)) { true })
        var notices = 0
        fun sample(evidence: LocalCompletionObservation, partial: Boolean = true) {
            store.observe(context, listOf(downloading), { true }, { check(partial); evidence }, { error("failure") },
                offerReview = { error("delivery") }, samplePartial = partial,
                postFiles = { notices++; true }) { _, _ -> error("Whole transfer unfinished") }
        }
        val partial = initial.copy(verifiedNonempty = 1)
        sample(partial, false)
        sample(initial)
        sample(initial.copy(verifiedNonempty = null))
        sample(partial.copy(status = downloading.copy(nativeReviewToken = "changed")))
        assertEquals(0, notices)
        assertTrue(store.pause(context, entry))
        val paused = store.read(context)!!.single { it.fileCount == 1 }
        assertFalse(store.resume(context, paused, partial) { true })
        assertTrue(store.resume(context, paused, initial) { true })
        sample(partial)
        sample(partial)
        assertEquals(1, notices)
        val posted = store.read(context)!!.single { it.fileCount == 1 }
        assertEquals(DurableDownloadNotices.State.POSTED, posted.state)
        assertEquals(1, posted.trigger?.verified)
        assertEquals(3, posted.trigger?.selected)
        assertNull(store.read(context)!!.single { it.fileCount == null }.trigger)
        assertEquals(DurableDownloadNotices.State.WAITING, store.read(context)!!.single { it.fileCount == null }.state)
    }

    @Test fun uploadTargetNeedsBothFreshAndObservedCountersAndPreservesRatio() {
        enable(ratio = 100, upload = 4096)
        val restored = store.read(context)!!.single()
        assertEquals(4096, restored.uploadedMiB)
        val target = 4096 * 1048576L
        var notices = 0
        fun sample(up: Long, proof: Long, downloaded: Long) {
            val status = complete.copy(payloadDownloadedBytes = downloaded, payloadUploadedBytes = up)
            store.observe(context, listOf(status), { true }, {
                LocalCompletionObservation(status.copy(payloadUploadedBytes = proof), listOf(0), true)
            }, { null }) { _, _ -> notices++; true }
        }
        sample(target - 1, target, 1)
        sample(target, target - 1, 1)
        sample(target, target, target + 1)
        assertEquals(restored, store.read(context)!!.single())
        assertEquals(0, notices)
        sample(target, target, target)
        sample(target, target, target)
        assertEquals(1, notices)
    }

    @Test fun uploadAloneAcceptsZeroDownloadedAndFormatFourKeepsNoUploadGate() {
        enable(upload = 1)
        val restored = store.read(context)!!.single()
        assertTrue(restored.reached(complete.copy(payloadDownloadedBytes = 0, payloadUploadedBytes = 1048576)))
        val file = java.io.File(context.noBackupFilesDir, "download-notices.bin")
        val bytes = file.readBytes()
        java.nio.ByteBuffer.wrap(bytes).putInt(5)
        file.writeBytes(bytes.copyOf(bytes.size - 4))
        assertEquals(restored, store.read(context)!!.single())
        java.nio.ByteBuffer.wrap(bytes).putInt(4)
        file.writeBytes(bytes.copyOf(bytes.size - 8))
        assertEquals(restored.copy(uploadedMiB = null), store.read(context)!!.single())
    }

    @Test fun ratioWaitsForBothExactCountersAndFreshProofBeforeClaimingOnce() {
        enable(ratio = 125)
        val restored = store.read(context)!!.single()
        assertEquals(125, restored.ratioPercent)
        var notices = 0
        fun sample(down: Long, up: Long, observed: Long = up) {
            val status = complete.copy(payloadDownloadedBytes = down, payloadUploadedBytes = up)
            store.observe(context, listOf(status), { true }, {
                LocalCompletionObservation(status.copy(payloadUploadedBytes = observed), listOf(0), true)
            }, { null }) { _, _ -> notices++; true }
        }
        sample(0, 500)
        sample(Long.MAX_VALUE, Long.MAX_VALUE)
        sample(100, 124)
        sample(100, 125, 124)
        assertEquals(restored, store.read(context)!!.single())
        assertEquals(0, notices)
        sample(100, 125)
        sample(100, 200)
        assertEquals(1, notices)
        assertEquals(DurableDownloadNotices.State.POSTED, store.read(context)!!.single().state)
    }

    @Test fun collectionConditionReadsOnlyReviewedLocalMembershipBeforePosting() {
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val collections = TransferCollectionStore(context)
        val identity = downloading.localRecordIdentity()
        val selection = LocalCompletionTemplates.Selection(LocalCompletionWatches.key(downloading), 100, listOf(0))
        val template = requireNotNull(LocalCompletionTemplates.saveSelection(context, emptyList(),
            LocalCompletionWatches.Rule.DEFAULT, selection)).single()
        val evidence = LocalCompletionObservation(downloading, listOf(0), false)
        fun arm(name: String) = store.enable(context, template, evidence, name) { true }
        assertTrue(collections.add("other account", identity, "Films"))
        assertFalse(arm("Films"))
        assertTrue(collections.add(scope, identity, "Films"))
        assertFalse(arm("films"))
        assertTrue(arm("Films"))
        val entry = store.read(context)!!.single()
        assertEquals("Films", entry.collection)
        assertFalse(entry.toString().contains("Films"))
        assertTrue(store.pause(context, entry))
        val paused = store.read(context)!!.single()
        assertTrue(collections.remove(scope, identity, "Films"))
        assertFalse(store.resume(context, paused, evidence) { true })
        assertTrue(collections.add(scope, identity, "Films"))
        assertTrue(store.resume(context, paused, evidence) { true })
        var posted = 0
        fun finish() = store.observe(context, listOf(complete), { true },
            { LocalCompletionObservation(complete, listOf(0), true) }, { null }) { _, _ -> posted++; true }
        assertTrue(collections.remove(scope, identity, "Films"))
        finish()
        assertEquals(DurableDownloadNotices.State.OUTSIDE, store.read(context)!!.single().state)
        assertTrue(collections.add(scope, identity, "Films"))
        finish()
        assertEquals(0, posted)
        assertTrue(arm("Films"))
        finish()
        finish()
        assertEquals(1, posted)
        assertEquals(listOf("Films"), collections.readForEdit(scope, identity))
    }

    @Test fun exactSelectionAcrossRestartClaimsBeforeDispatchAndNeverReplaysUncertainNotice() {
        enable()
        val restored = complete.copy(nativeReviewToken = "after-restart")
        fun checkEvent(row: LocalTransferStatus) {
            store.observe(context, listOf(row), { true }, { LocalCompletionObservation(row, listOf(0), true) },
                { error("Wrong event") }) { _, _ ->
                val claimed = store.read(context)!!.single()
                assertEquals(DurableDownloadNotices.State.CLAIMED, claimed.state)
                val trigger = requireNotNull(claimed.trigger)
                assertEquals(DurableDownloadNotices.Event.COMPLETE, trigger.event)
                assertEquals(1, trigger.selected)
                assertFalse(trigger.summary().contains("after-restart"))
                assertFalse(java.io.File(context.noBackupFilesDir, "download-notices.bin")
                    .readBytes().decodeToString().contains("after-restart"))
                throw IllegalStateException("Lost post response")
            }
        }
        checkEvent(restored.copy(savePath = "/another"))
        assertEquals(DurableDownloadNotices.State.WAITING, store.read(context)!!.single().state)
        assertThrows(IllegalStateException::class.java) { checkEvent(restored) }
        checkEvent(restored)
        assertEquals(DurableDownloadNotices.State.CLAIMED, store.read(context)!!.single().state)
    }

    @Test fun editsSurviveRestartAndInvalidateOldObservationsWithoutRearming() {
        enable()
        val old = store.read(context)!!.single()
        val draft = old.rule.copy(minimumSelectedMiB = 1)
        assertFalse(store.revise(context, old, draft) { false })
        assertFalse(store.revise(context, old, old.rule.copy(onError = true)) { true })
        store.observe(context, listOf(complete), { true }, {
            assertTrue(store.revise(context, old, draft) { true })
            LocalCompletionObservation(complete, listOf(0), true)
        }, { null }) { _, _ -> error("Old check") }
        val updated = store.read(context)!!.single()
        assertEquals(old.copy(rule = draft, at = updated.at), updated)
        assertFalse(store.pause(context, old))
        assertTrue(store.pause(context, updated))
        val paused = store.read(context)!!.single()
        assertTrue(store.revise(context, paused, draft.copy(offerHandoff = true)) { true })
        val edited = store.read(context)!!.single()
        assertEquals(DurableDownloadNotices.State.PAUSED, edited.state)
        assertTrue(store.resume(context, edited, LocalCompletionObservation(downloading, listOf(0), false)) { true })
        store.observe(context, listOf(complete), { true }, {
            LocalCompletionObservation(complete, listOf(0), true)
        }, { null }) { _, _ -> error("Size condition") }
        val finished = store.read(context)!!.single()
        assertEquals(DurableDownloadNotices.State.CONDITIONS, finished.state)
        assertFalse(store.revise(context, finished, old.rule) { true })
    }

    @Test fun cancelledDuringNativeReadCannotPost() {
        enable()
        store.observe(context, listOf(complete), { true }, {
            assertTrue(store.remove(context, store.read(context)!!.single()))
            LocalCompletionObservation(complete, listOf(0), true)
        }, { null }) { _, _ -> error("Revoked") }
        assertTrue(store.read(context)!!.isEmpty())
    }

    @Test fun pausedRuleRequiresFreshRunningEvidenceAndRejectsStaleCallbacks() {
        enable()
        val original = store.read(context)!!.single()
        assertTrue(store.pause(context, original))
        val paused = store.read(context)!!.single()
        assertEquals(DurableDownloadNotices.State.PAUSED, paused.state)
        store.observe(context, listOf(complete), { true }, { error("Paused") }, { null }) { _, _ -> error("Paused") }
        val current = LocalCompletionObservation(downloading.copy(nativeReviewToken = "after"), listOf(0), false)
        assertFalse(store.resume(context, paused, LocalCompletionObservation(complete, listOf(0), true)) { true })
        assertFalse(store.resume(context, paused, LocalCompletionObservation(downloading, listOf(1), false)) { true })
        assertFalse(store.resume(context, paused, current) { false })
        assertTrue(store.resume(context, paused, current) { true })
        assertFalse(store.pause(context, original))
        assertFalse(store.resume(context, paused, current) { true })
        var count = 0
        repeat(2) {
            store.observe(context, listOf(complete), { true }, {
                LocalCompletionObservation(complete, listOf(0), true)
            }, { null }) { _, _ -> count++; true }
        }
        assertEquals(1, count)
    }

    @Test fun changedFilesCannotPost() {
        enable()
        store.observe(context, listOf(complete), { true }, {
            LocalCompletionObservation(complete, listOf(1), true)
        }, { null }) { _, _ -> error("Wrong selection") }
        assertEquals(DurableDownloadNotices.State.CHANGED, store.read(context)!!.single().state)
    }

    @Test fun restoredOfferRequiresFreshSuccessfulPostAndDoesNotReplay() {
        enable(offer = true)
        val live = LocalCompletionWatches()
        val row = complete.copy(nativeReviewToken = "new-generation")
        fun observe(watches: LocalCompletionWatches) = store.observe(context, listOf(row), { true },
            { LocalCompletionObservation(row, listOf(0), true) }, { null }, watches::offerPostedCompletion) { _, _ -> true }
        observe(live)
        observe(live)
        val entry = live.centre.value.single()
        assertTrue(entry.offerHandoff)
        assertEquals(LocalCompletionWatches.Outcome.DELIVERED, entry.outcome)
        assertTrue(live.settleOffer(entry, LocalCompletionWatches.Outcome.WEBHOOK_UNCERTAIN))
        assertFalse(live.settleOffer(entry, LocalCompletionWatches.Outcome.HANDOFF_UNCERTAIN))
        val restarted = LocalCompletionWatches()
        observe(restarted)
        assertTrue(restarted.centre.value.isEmpty())
    }

    @Test fun blockedPostNeverCreatesDeliveryReview() {
        enable(offer = true)
        store.observe(context, listOf(complete), { true },
            { LocalCompletionObservation(complete, listOf(0), true) }, { null },
            { error("No delivery without a posted notice") }) { _, _ -> false }
        assertEquals(DurableDownloadNotices.State.BLOCKED, store.read(context)!!.single().state)
    }

    @Test fun nameOnlyEditPreservesScopeAndPauseAndRejectsStaleEdits() {
        enable()
        val initial = store.read(context)!!.single()
        assertEquals("Local completion", initial.displayName)
        assertTrue(store.pause(context, initial))
        val paused = store.read(context)!!.single()
        for (bad in listOf("", " leading", "a".repeat(49), "a\u202eb", "x\ny"))
            assertFalse(store.revise(context, paused, paused.rule, bad) { true })
        assertFalse(store.revise(context, paused, paused.rule, "Weekly") { false })
        assertTrue(store.revise(context, paused, paused.rule, "Weekly") { true })
        assertFalse(store.revise(context, paused, paused.rule, "Stale") { true })
        val renamed = store.read(context)!!.single()
        assertEquals("Weekly", renamed.displayName)
        assertEquals(paused.copy(nickname = "Weekly", at = renamed.at), renamed)
        assertFalse(renamed.toString().contains("Weekly"))
    }

    @Test fun eitherUploadGoalMustBeTheSameAcrossBothNativeSamples() {
        enable(ratio = 100, upload = 1, either = true)
        val saved = store.read(context)!!.single()
        assertTrue(saved.either)
        val ratioOnly = complete.copy(payloadDownloadedBytes = 123, payloadUploadedBytes = 123)
        val volumeOnly = complete.copy(payloadDownloadedBytes = 0, payloadUploadedBytes = 1048576)
        assertTrue(saved.reached(ratioOnly))
        assertTrue(saved.reached(volumeOnly))
        assertFalse(saved.reached(complete.copy(payloadDownloadedBytes = 0, payloadUploadedBytes = 123)))
        var posts = 0
        fun sample(proof: LocalTransferStatus) {
            store.observe(context, listOf(ratioOnly), { true }, {
                LocalCompletionObservation(proof, listOf(0), true)
            }, { null }) { _, _ -> posts++; true }
        }
        sample(volumeOnly)
        assertEquals(0, posts)
        assertEquals(saved, store.read(context)!!.single())
        sample(ratioOnly)
        sample(ratioOnly)
        assertEquals(1, posts)
        assertTrue(store.read(context)!!.single().either)
    }

    @Test fun previewChecksTheSameLiveSelectionAndConflictsWithoutArming() {
        val key = LocalCompletionWatches.key(downloading)
        val selection = LocalCompletionTemplates.Selection(key, 100, listOf(0))
        val template = LocalCompletionTemplates.saveSelection(context, emptyList(),
            LocalCompletionWatches.Rule.DEFAULT, selection)!!.single()
        val evidence = LocalCompletionObservation(downloading, listOf(0), false, 1, 0)
        val draft = DurableDownloadNotices.Draft(uploadedMiB = 1)
        val report = requireNotNull(store.preview(context, template, evidence, draft) { true })
        assertTrue(report.contains(downloading.infoHash))
        assertTrue(report.contains("Upload condition pending"))
        assertNull(store.preview(context, template, evidence, draft) { false })
        assertNull(store.preview(context, template, evidence.copy(selectedFiles = listOf(1)), draft) { true })
        assertNull(store.preview(context, template, evidence, draft.copy(either = true)) { true })
        assertTrue(store.read(context)!!.isEmpty())
        assertTrue(store.enable(context, template, evidence, uploadedMiB = 1) { true })
        assertNull(store.preview(context, template, evidence, draft) { true })
        assertEquals(1, store.read(context)!!.size)
    }
}
