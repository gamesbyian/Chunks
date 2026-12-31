package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.snapshots.BiglyBackupClient
import io.github.gamesbyian.chunks.snapshots.ClientBackupPlan
import io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1
import io.github.gamesbyian.chunks.snapshots.restoreBackupTo
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BiglyBtQueueRpcTest {
    @Test fun liveConnectedCountsMayChangeWithoutChangingRegistration() = runBlocking {
        val fixture = Fixture()
        val rpc = fixture.client()
        val env = io.github.gamesbyian.chunks.model.EnvironmentId("bigly-test")
        var read = 0
        fixture.alterSibling = { row ->
            val seeds = read++ % 2
            row.put("status", 4).put("status.biglybt", 50)
                .put("peersConnected", 1).put("seeders", seeds).put("leechers", 1 - seeds)
        }
        val rows = io.github.gamesbyian.chunks.model.RemoteProtocolObservations.bigly(env, rpc.transfers())
        val active = rows.single { it.originalName == "Synthetic B" }
        assertEquals(1, active.peers)
        assertEquals(1, active.swarm?.connectedSeeds)
        assertTrue(active.swarm?.trackerReportedSeeds == null && rows.filterNot { it === active }.all { it.swarm == null })
        for (bad in listOf(-1, 1, "0", 0.5, JSONObject.NULL)) {
            fixture.alterSibling = { row ->
                row.put("status", 4).put("status.biglybt", 50)
                    .put("peersConnected", 0).put("seeders", bad).put("leechers", 0)
            }
            assertTrue(rpc.transfers().swarms.isEmpty())
        }
        fixture.alterSibling = { row ->
            row.put("peersConnected", 0).put("seeders", 0).put("leechers", 0)
        }
        assertTrue(rpc.transfers().swarms.isEmpty())
        assertTrue(fixture.writes.isEmpty())
    }

    @Test fun bytesSentMayGrowDuringAReadAndTheQueuePlaceNeedsOneWholeQueue() = runBlocking {
        val fixture = Fixture()
        val rpc = fixture.client()
        val env = io.github.gamesbyian.chunks.model.EnvironmentId("bigly-test")
        suspend fun rows() = io.github.gamesbyian.chunks.model.RemoteProtocolObservations.bigly(env, rpc.transfers())
        var sent = 4_096L
        fixture.alterSibling = { row -> row.put("uploadedEver", sent++) }
        val changed = rows()
        assertTrue(changed.single { it.originalName == "Synthetic B" }.uploadedBytes!! > 4_096L)
        assertEquals(listOf(1, 2, 3), changed.map { it.clientQueuePlace }.sortedBy { it })
        for (bad in listOf(-1, "7", 0.5, JSONObject.NULL)) {
            fixture.alterSibling = { row -> row.put("uploadedEver", bad) }
            assertEquals(null, rows().single { it.originalName == "Synthetic B" }.uploadedBytes)
        }
        fixture.alterSibling = { row -> row.put("queuePosition", 1) }
        assertTrue("two jobs share a place", rows().all { it.clientQueuePlace == null })
        assertTrue(fixture.writes.isEmpty())
    }

    @Test fun exactRosterAndExactSelectedRegistrationGateOneWriteAndFullReadback() = runBlocking {
        val fixture = Fixture()
        val client = fixture.client()
        val reviewed = client.reviewQueue()
        assertTrue(reviewed.roster.allStoppedAndKnown)
        assertEquals(listOf(65L, 66L, 67L), reviewed.roster.rows.map { it.id })
        val row = reviewed.roster.rows.last()
        var boundaries = 0
        val moved = withContext(ClientOperationWriteBoundary { boundaries++ }) {
            client.moveInQueue(reviewed, row, BiglyBtQueueMove.EARLIER)
        }
        assertTrue(moved is ClientOperationOutcome.Verified)
        assertEquals(1, boundaries)
        assertEquals(listOf("queue-move-up" to row.id), fixture.writes)
        assertEquals(listOf(65L, 67L, 66L), client.reviewQueue().roster.rows.map { it.id })
    }

    @Test fun aFinishedJobGetsNewNamesAndANewFolderWithoutTouchingWhatIsThere() = runBlocking {
        val hash = "a".repeat(40)
        val fixture = Fixture().apply {
            seeds = true; filled = true; titleA = "Show"; taken = setOf("Taken", "taken.mkv")
            folders = mapOf('A' to "/fixture/payload/Show", 'B' to "/fixture/b", 'C' to "/fixture/c")
            names[1] = "Season 1/file1.mkv"
        }
        val rpc = fixture.client()
        suspend fun view() = rpc.transfers().let { requireNotNull(BiglyBtLifecycleClient(rpc.Reports(it), it.jobs.first()).folders()) }
        suspend fun rename(name: String, index: Int? = null): ClientOperationOutcome {
            val view = view()
            val files = view.files(hash)
            val from = if (index == null) files.first().path.substringBefore('/') else files[index].path
            return ClientOperations(view, 2, 0).rename(hash, files, listOf(ClientRename.named(index, from, name)))
        }
        withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
            assertEquals(listOf("Show/file0", "Show/Season 1/file1.mkv"), view().files(hash).map { it.path })
            assertEquals("/fixture/payload", view().torrent(hash)?.downloadDirectory)
            // Only the folder of the whole job can be renamed, not the ones inside it.
            assertEquals(listOf("Show"), io.github.gamesbyian.chunks.RemoteFileRename.choices(view().files(hash), "", innerFolders = false)
                .filter { it.index == null }.map { it.path })
            assertTrue(rename("Season 1 Episode 1.mkv", 1) is ClientOperationOutcome.Verified)
            assertEquals("Season 1/Season 1 Episode 1.mkv", fixture.names[1])
            assertTrue(rename("taken.mkv", 0) is ClientOperationOutcome.Refused)
            assertTrue(rename("New Show") is ClientOperationOutcome.Verified)
            assertEquals("/fixture/payload/New Show", fixture.folders['A'])
            assertTrue(rename("Taken") is ClientOperationOutcome.Refused)
            assertEquals("the title is put back", "New Show", fixture.titleA)
            assertEquals("/fixture/payload/New Show", fixture.folders['A'])
            val moved = ClientOperations(view(), 2, 0).setLocation(hash, "/fixture/library", moveData = true)
            assertTrue("$moved", moved is ClientOperationOutcome.Pending && "new folder" in moved.reason)
            assertEquals("/fixture/library/New Show", fixture.folders['A'])
            fixture.folders += 'B' to "/fixture/library/New Show"
            val before = fixture.writes.size
            assertTrue("another job uses these files", rename("Other") is ClientOperationOutcome.Refused)
            // XMWebUI would clear the limits in the same edit.
            fixture.folders += 'B' to "/fixture/b"
            fixture.upCap = 5
            assertTrue(rename("x.mkv", 0) is ClientOperationOutcome.Refused)
            assertEquals(before, fixture.writes.size)
        }
    }

    /** BiglyBT drops the bytes of a one-file job for whatever already has its name in the new folder. */
    @Test fun aJobOfOneFileIsNeverMoved() = runBlocking {
        val hash = "a".repeat(40)
        val fixture = Fixture().apply { bands.removeAt(1); wanted.removeAt(1); seeds = true }
        val rpc = fixture.client()
        val snapshot = rpc.transfers()
        val job = snapshot.jobs.first().copy(totalBytes = 100, selectedBytes = 100, selectedCompletedBytes = 100)
        val changed = snapshot.copy(jobs = listOf(job) + snapshot.jobs.drop(1))
        val view = requireNotNull(BiglyBtLifecycleClient(rpc.Reports(changed), job).folders())
        withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
            assertTrue(requireNotNull(view.moveFilesProblem(hash)).contains("lose the file"))
            val readsBefore = fixture.fileFactsReads
            val refused = runCatching { view.setLocation(hash, "/fixture/new", moveData = true) }.exceptionOrNull()
            assertTrue(refused is ClientRefusedException && refused.message.orEmpty().contains("lose the file"))
            assertEquals(2, fixture.fileFactsReads - readsBefore)
            assertTrue(fixture.writes.isEmpty())
        }
    }

    @Test fun aSelectionMovesOneVerifiedStepAtATimeFromOneReview() = runBlocking {
        val fixture = Fixture()
        val client = fixture.client()
        val snapshot = client.transfers()
        val reports = client.Reports(snapshot)
        val environment = io.github.gamesbyian.chunks.model.EnvironmentId("bigly-test")
        val rows = io.github.gamesbyian.chunks.model.RemoteProtocolObservations.bigly(environment, snapshot)
            .filter { it.originalName != "Synthetic A" }
        assertEquals(2, rows.size)
        val receipts = io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner()
        val plan = io.github.gamesbyian.chunks.planBatchQueue(environment, "BiglyBT",
            io.github.gamesbyian.chunks.BiglyBatchQueue(reports, reports.reviewQueue()), rows,
            io.github.gamesbyian.chunks.BatchQueueEdge.FRONT) { true }
        assertTrue(fixture.writes.isEmpty())
        val lines = io.github.gamesbyian.chunks.runBatchQueues(listOf(plan), receipts) { true }
        assertEquals(listOf("BiglyBT: moved to the front, confirmed."), lines)
        assertEquals(listOf("queue-move-top" to 67L, "queue-move-top" to 66L), fixture.writes)
        assertEquals(listOf(66L, 67L, 65L), client.reviewQueue().roster.rows.map { it.id })

        // The listed registration still answers in a fresh read, and a replaced one does not.
        val hash = rows.first().key.infoHash
        assertEquals(66L, reports.sameJobIn(client.Reports(client.transfers()), hash)?.nativeId)
        fixture.alterSibling = { it.put("addedDate", 99) }
        assertEquals(null, reports.sameJobIn(client.Reports(client.transfers()), hash))
    }

    @Test fun changedNativeIdentityAndMissingPermissionRefuseBeforeWrite() = runBlocking {
        val fixture = Fixture()
        val client = fixture.client()
        val review = client.reviewQueue()
        val row = review.roster.rows.last()
        val target = BiglyBtQueueMove.FRONT
        assertTrue(client.moveInQueue(review, row, target) is ClientOperationOutcome.Refused)
        val sameAccount = fixture.client()
        withContext(ClientOperationWriteBoundary { error("Wrong review cannot dispatch") }) {
            assertTrue(sameAccount.moveInQueue(review, row, target) is ClientOperationOutcome.Refused)
            fixture.changedDuringSelectedRead = true
            assertTrue(client.moveInQueue(review, row, target) is ClientOperationOutcome.Refused)
        }
        assertTrue(fixture.writes.isEmpty())
    }

    @Test fun unchangedRosterFromANewServerSessionRequiresFreshQueueReview() = runBlocking {
        val fixture = Fixture()
        val client = fixture.client()
        val review = client.reviewQueue()
        fixture.challenge = "replacement"
        val outcome = withContext(ClientOperationWriteBoundary { error("Stale review") }) {
            client.moveInQueue(review, review.roster.rows.last(), BiglyBtQueueMove.FRONT)
        }
        assertTrue(outcome is ClientOperationOutcome.Refused)
        assertTrue(fixture.writes.isEmpty())
        val fresh = client.reviewQueue()
        assertEquals(review.roster, fresh.roster)
        assertTrue(withContext(ClientOperationWriteBoundary {}) {
            client.moveInQueue(fresh, fresh.roster.rows.last(), BiglyBtQueueMove.FRONT)
        } is ClientOperationOutcome.Verified)
        assertEquals(listOf("queue-move-top" to 67L), fixture.writes)
    }

    @Test fun blockingRowsExplainOnlyMissingEvidenceWithoutPaths() {
        val fixture = Fixture()
        val raw = fixture.row('A', 1)
        fun row() = BiglyBtQueueRoster.read(JSONArray().put(raw)).rows.single()
        assertTrue(row().blockers().isEmpty())
        raw.put("isForced", true).put("metadataPercentComplete", 0.5)
        raw.remove("downloadDir")
        raw.remove("addedDate")
        val blocked = row()
        assertTrue(!blocked.stoppedAndKnown)
        assertEquals(listOf("Clean stop unconfirmed", "Metadata incomplete", "Missing location information",
            "Missing registration time or counters"), blocked.blockers())
        assertTrue("a move does not need stopped jobs", "Clean stop unconfirmed" !in blocked.blockers(moving = true))
    }

    @Test fun normalizedStoppedCannotAuthorizeMovesOrLimitsWithoutNativeProof() = runBlocking {
        for ((key, value) in listOf(
            "status.biglybt" to 65, "status.biglybt" to 100, "status.biglybt" to null,
            "status.biglybt" to "70", "isForced" to true, "isForced" to null,
            "error" to 1, "error" to null
        )) {
            val fixture = Fixture()
            val client = fixture.client()
            val review = client.reviewQueue()
            val limits = client.limits()
            fixture.alterSibling = { it.put(key, value) }
            assertTrue(!client.reviewQueue().roster.allStoppedAndKnown)
            assertTrue(client.limits().available(BiglyLimit.TOTAL).isEmpty())
            val result = withContext(ClientOperationWriteBoundary { error("Unsafe sibling") }) {
                client.moveInQueue(review, review.roster.rows.last(), BiglyBtQueueMove.FRONT)
            }
            assertTrue(result is ClientOperationOutcome.Refused)
            assertTrue(client.limitEditor { true }.apply(limits, BiglyLimit.TOTAL, 5) is
                SettingEditOutcome.ChangedSinceReview)
            assertTrue(fixture.writes.isEmpty())
        }
    }

    @Test fun uncertainOrUnexpectedReadbackNeverRetries() = runBlocking {
        for (loseReply in listOf(true, false)) {
            val fixture = Fixture(lostAcknowledgement = loseReply, changeBystander = !loseReply)
            val client = fixture.client()
            val review = client.reviewQueue()
            val row = review.roster.rows.last()
            val moved = withContext(ClientOperationWriteBoundary { }) {
                client.moveInQueue(review, row, BiglyBtQueueMove.FRONT)
            }
            if (loseReply) assertTrue(moved is ClientOperationOutcome.Uncertain)
            else assertTrue(moved is ClientOperationOutcome.Pending)
            assertEquals(listOf("queue-move-top" to row.id), fixture.writes)
        }
    }

    @Test fun queueMovesRequireStableRegistrationAndStoppedCounters() = runBlocking {
        for (change in listOf("live", "replaced", "stopped", "missing")) {
            val fixture = Fixture()
            val client = fixture.client()
            var sent = 0
            fixture.alterSibling = { row ->
                if (change != "stopped") row.put("status", 4).put("status.biglybt", 50)
                row.put("downloadedEver", 1_000 + sent++)
            }
            val review = client.reviewQueue()
            assertEquals(change == "stopped", review.roster.allStoppedAndKnown)
            assertTrue(review.roster.movable)
            when (change) {
                "replaced" -> fixture.alterSibling = {
                    it.put("status", 4).put("status.biglybt", 50).put("addedDate", 99)
                }
                "missing" -> fixture.alterSibling = {
                    it.put("status", 4).put("status.biglybt", 50).remove("downloadedEver")
                }
            }
            val moved = withContext(ClientOperationWriteBoundary {}) {
                client.moveInQueue(review, review.roster.rows.last(), BiglyBtQueueMove.FRONT)
            }
            if (change == "live") assertTrue("$change: $moved", moved is ClientOperationOutcome.Verified)
            else assertTrue("$change: $moved", moved is ClientOperationOutcome.Refused && fixture.writes.isEmpty())
        }
    }

    @Test fun pendingMetadataAndAmbiguousNativeOrderCannotAuthorizeAWrite() = runBlocking {
        val fixture = Fixture(firstActive = true)
        val client = fixture.client()
        val review = client.reviewQueue()
        assertTrue(!review.roster.allStoppedAndKnown)
        val outcome = withContext(ClientOperationWriteBoundary { error("Active client cannot dispatch") }) {
            client.moveInQueue(review, review.roster.rows.last(), BiglyBtQueueMove.FRONT)
        }
        assertTrue(outcome is ClientOperationOutcome.Refused)
        assertTrue(fixture.writes.isEmpty())
        val duplicate = JSONArray().put(fixture.row('A', 1)).put(fixture.row('B', 1))
        assertTrue(runCatching { BiglyBtQueueRoster.read(duplicate) }.exceptionOrNull() is IOException)
    }

    @Test fun clientWideSettingsCannotCrossAccountsOrImplicitlyChangeAnotherLimit() = runBlocking {
        val fixture = Fixture()
        val client = fixture.client()
        val first = client.limits()
        val editor = client.limitEditor { true }
        assertTrue(editor.apply(first, BiglyLimit.DOWNLOADS, 5) is SettingEditOutcome.Refused)
        assertTrue(editor.apply(first, BiglyLimit.TOTAL, 3) is SettingEditOutcome.Refused)
        assertTrue(editor.apply(first, BiglyLimit.DOWNLOADS, 0) is SettingEditOutcome.Refused)
        assertTrue(fixture.client().limitEditor { true }.apply(first, BiglyLimit.TOTAL, 7) is SettingEditOutcome.Refused)
        assertTrue(client.limitEditor { false }.apply(first, BiglyLimit.TOTAL, 7) is SettingEditOutcome.Refused)
        fixture.active = 5
        assertTrue(editor.apply(first, BiglyLimit.DOWNLOADS, 2) is SettingEditOutcome.ChangedSinceReview)
        fixture.active = 4
        fixture.challenge = "restarted"
        assertTrue(editor.apply(first, BiglyLimit.TOTAL, 6) is SettingEditOutcome.ChangedSinceReview)
        val stopped = client.limits()
        fixture.started = true
        assertTrue(editor.apply(stopped, BiglyLimit.TOTAL, 6) is SettingEditOutcome.ChangedSinceReview)
        assertTrue(editor.apply(client.limits(), BiglyLimit.TOTAL, 6) is SettingEditOutcome.Refused)
        assertTrue(fixture.writes.isEmpty())
    }

    @Test fun readOnlyDetailsAreTypedAndInvalidateStaleEdits() = runBlocking {
        val fixture = Fixture()
        val client = fixture.client()
        val before = client.limits()
        assertEquals(listOf("Random port on launch · Off (read-only)", "DHT · Enabled or starting (read-only)"), before.readOnlyDetails)
        assertEquals(150L, before[BiglyLimit.RATIO])
        fixture.details.put("peer-port", 61738)
        assertTrue(client.limitEditor { true }.apply(before, BiglyLimit.TOTAL, 7) is SettingEditOutcome.ChangedSinceReview)
        assertTrue(fixture.writes.isEmpty())
        fixture.details.put("peer-port", 65536).put("peer-port-random-on-start", "false")
            .put("encryption", "private response").put("dht-enabled", 1).put("seedRatioLimited", false)
        assertTrue(client.limits().readOnlyDetails.isEmpty())
        assertTrue(client.limits().available(BiglyLimit.RATIO).isEmpty())
        fixture.details.put("seedRatioLimit", 0)
        assertEquals("Off", BiglyLimit.RATIO.display(client.limits()[BiglyLimit.RATIO]))
    }

    @Test fun nativeFloatRatioMustRoundTripExactlyAndNeedsAStoppedRoster() = runBlocking {
        val fixture = Fixture()
        val client = fixture.client()
        val edit = client.limitEditor { true }
        val field = BiglyLimit.RATIO
        val first = client.limits()
        fixture.details.put(field.key, 1.125)
        assertTrue(edit.apply(first, field, 110) is SettingEditOutcome.ChangedSinceReview)
        val precise = client.limits()
        assertTrue("Stop ratio · 1.125 (read-only)" in precise.readOnlyDetails)
        assertTrue(edit.apply(precise, field, 110) is SettingEditOutcome.Refused)
        fixture.details.put(field.key, 1.5)
        fixture.started = true
        assertTrue(edit.apply(client.limits(), field, 110) is SettingEditOutcome.Refused)
        fixture.started = false
        assertTrue(edit.apply(first, field, 100001) is SettingEditOutcome.Refused)
        assertTrue(fixture.writes.isEmpty())
        assertTrue(edit.apply(first, field, 110) is SettingEditOutcome.Verified)
        assertEquals("1.1", field.display(client.limits()[field]))
        assertTrue(edit.apply(client.limits(), field, 0) is SettingEditOutcome.Verified)
        assertEquals(listOf(field.key to 110L, field.key to 0L), fixture.writes)
    }

    @Test fun zeroActiveLimitKeepsSlotsBlockedButAllowsIndependentDefaults() = runBlocking {
        val fixture = Fixture()
        fixture.active = 0L
        val client = fixture.client()
        val before = client.limits()
        val edit = client.limitEditor { true }
        assertTrue(edit.apply(before, BiglyLimit.DOWNLOADS, 1) is SettingEditOutcome.Refused)
        assertTrue(edit.apply(before, BiglyLimit.TOTAL, 5) is SettingEditOutcome.Refused)
        assertTrue(edit.apply(before, BiglyLimit.SUFFIX, 1) is SettingEditOutcome.Verified)
        assertEquals(listOf("rename-partial-files" to 1L), fixture.writes)
        assertEquals(0L, client.limits().total)
    }

    @Test fun defaultsRequireBooleanProofAndSendOneNativeSwitchAtATime() = runBlocking {
        val fixture = Fixture()
        val client = fixture.client()
        val edit = client.limitEditor { true }
        val before = client.limits()
        assertEquals(400L, before.peersGlobal)
        assertEquals(80L, before.peersPerTransfer)
        assertTrue(edit.apply(before, BiglyLimit.START, 2) is SettingEditOutcome.Refused)
        fixture.autoStart = "true"
        assertTrue(edit.apply(client.limits(), BiglyLimit.START, 0) is SettingEditOutcome.Refused)
        assertTrue(edit.apply(before, BiglyLimit.SUFFIX, 1) is SettingEditOutcome.ChangedSinceReview)
        assertTrue(fixture.writes.isEmpty())
        fixture.autoStart = true
        assertTrue(edit.apply(before, BiglyLimit.START, 0) is SettingEditOutcome.Verified)
        assertTrue(edit.apply(client.limits(), BiglyLimit.SUFFIX, 1) is SettingEditOutcome.Verified)
        assertEquals(listOf("start-added-torrents" to 0L, "rename-partial-files" to 1L), fixture.writes)
        assertTrue(!fixture.started)
    }

    @Test fun downloadCapRequiresBothRateFlagsAndPreservesUpload() = runBlocking {
        val fixture = Fixture()
        val client = fixture.client()
        val edit = client.limitEditor { true }
        val field = BiglyLimit.RATE
        fixture.missingRate = true
        assertTrue(edit.apply(client.limits(), field, 125) is SettingEditOutcome.Refused)
        fixture.missingRate = false
        val before = client.limits()
        assertEquals(0L, before[field])
        assertTrue(edit.apply(before, field, -1) is SettingEditOutcome.Refused)
        fixture.uploadRate = 50
        assertTrue(edit.apply(before, field, 125) is SettingEditOutcome.ChangedSinceReview)
        assertTrue(fixture.writes.isEmpty())
        assertTrue(edit.apply(client.limits(), field, 125) is SettingEditOutcome.Verified)
        assertEquals(125L, client.limits()[field])
        assertTrue(edit.apply(client.limits(), field, 0) is SettingEditOutcome.Verified)
        assertEquals(listOf("speed-limit-down" to 125L, "speed-limit-down" to 0L), fixture.writes)
        assertEquals(50L, fixture.uploadRate)
    }

    @Test fun connectionSettingsChangeWhileJobsRunAndQueueRulesDoNot() = runBlocking {
        val fixture = Fixture()
        val client = fixture.client()
        val edit = client.limitEditor { true }
        fixture.started = true
        var moved = 0L
        fixture.alterSibling = { it.put("status", 4).put("status.biglybt", 50).put("downloadedEver", ++moved) }
        for (field in listOf(BiglyLimit.TOTAL, BiglyLimit.DOWNLOADS, BiglyLimit.RATIO))
            assertTrue(edit.apply(client.limits(), field, 2) is SettingEditOutcome.Refused)
        assertTrue(edit.apply(client.limits(), BiglyLimit.UPLOAD, 37) is SettingEditOutcome.Verified)
        assertTrue(edit.apply(client.limits(), BiglyLimit.PORT, 65_536) is SettingEditOutcome.Refused)
        assertTrue(edit.apply(client.limits(), BiglyLimit.PORT, 51_515) is SettingEditOutcome.Verified)
        assertTrue(edit.apply(client.limits(), BiglyLimit.ENCRYPTION, 1) is SettingEditOutcome.Verified)
        assertEquals("Required", BiglyLimit.ENCRYPTION.display(client.limits()[BiglyLimit.ENCRYPTION]))
        assertEquals(listOf("speed-limit-up" to 37L, "peer-port" to 51_515L, "encryption" to 1L), fixture.writes)
        fixture.details.put("peer-port-random-on-start", true)
        assertTrue("a launch would replace it", edit.apply(client.limits(), BiglyLimit.PORT, 51_516) is SettingEditOutcome.Refused)
        assertEquals(3, fixture.writes.size)
    }

    @Test fun trafficTotalsAreTheClientsOwnAndNeverGuessed() = runBlocking {
        val fixture = Fixture()
        val client = fixture.client()
        assertEquals(ClientTrafficTotals(900, 70, ClientTrafficTotals.Scope.ALL_TIME), client.trafficTotals())
        assertEquals(client.trafficTotals(), io.github.gamesbyian.chunks.BiglyMonitorClient(client).trafficTotals())
        for (bad in listOf(JSONObject.NULL, -1, "900", 1.5)) {
            fixture.received = bad
            assertEquals(null, client.trafficTotals())
        }
        assertTrue(fixture.writes.isEmpty())
    }

    @Test fun defaultFolderIsReviewedWrittenOnceAndReadBack() = runBlocking {
        val fixture = Fixture()
        val client = fixture.client()
        val edit = client.folderEditor { true }
        val before = client.limits()
        for (bad in listOf("", "/", "relative", "/a/../b", "/fixture/other/"))
            assertTrue(bad, edit.apply(before, Unit, bad) is SettingEditOutcome.Refused)
        assertTrue(fixture.client().folderEditor { true }.apply(before, Unit, "/fixture/other") is SettingEditOutcome.Refused)
        val done = edit.apply(before, Unit, "/fixture/other")
        assertTrue(done is SettingEditOutcome.Verified && done.observed.folder == "/fixture/other")
        assertTrue(edit.apply(before, Unit, "/fixture/third") is SettingEditOutcome.ChangedSinceReview)
        assertEquals(1, fixture.writes.size)
    }

    @Test fun verifiedSettingsUseOneExactKeyAndNeverRepeatAnUnknownWrite() = runBlocking {
        for (lost in listOf(true, false)) {
            val fixture = Fixture(lostAcknowledgement = lost)
            val client = fixture.client()
            val first = client.limits()
            val result = client.limitEditor { true }.apply(first, BiglyLimit.TOTAL, 7)
            assertEquals(listOf("active-queue-size" to 7L), fixture.writes)
            if (lost) assertTrue(result is SettingEditOutcome.Uncertain)
            else assertTrue(result is SettingEditOutcome.Verified && result.observed.total == 7L)
        }
    }

    @Test fun peerFlagsOnlyForExactActiveRegistrationAndConsistentCounts() = runBlocking {
        for (case in listOf("ok", "invalid", "count", "extra", "replaced", "stopped", "session")) {
            val fixture = Fixture()
            fixture.started = case != "stopped"
            fixture.peerCase = case
            val rpc = fixture.client()
            val snapshot = rpc.transfers()
            val job = snapshot.jobs.first()
            if (case == "session") fixture.challenge = "new-session"
            fixture.changedDuringSelectedRead = case == "replaced"
            val result = runCatching { rpc.Reports(snapshot).peers(job) }
            if (case == "ok") assertEquals(BiglyBtRpc.PeerActivity(1, 1, 1, 0, 1), result.getOrThrow())
            else assertTrue(case, result.isFailure)
            assertTrue(fixture.writes.isEmpty())
        }
    }

    @Test fun publicSnapshotRechecksTheSelectedMagnetAndExactRegistration() = runBlocking {
        val fixture = Fixture()
        fixture.alterSibling = { row ->
            row.put("magnetLink", row.getString("magnetLink") + "&tr=http%3A%2F%2F127.0.0.1%3A1")
        }
        val rpc = fixture.client()
        val snapshot = rpc.transfers()
        val reports = rpc.Reports(snapshot)
        val job = snapshot.jobs.single { it.nativeId == 66L }
        val magnet = reports.snapshotMagnet(job)
        assertEquals("b".repeat(40), magnet.infoHash)
        assertTrue(magnet.uri.endsWith("&tr=http%3A%2F%2F127.0.0.1%3A1"))
        for (change in listOf("private", "pending", "replacement", "hybrid", "tracker")) {
            var reads = 0
            fixture.alterSibling = { row ->
                val original = row.getString("magnetLink")
                reads++
                when (change) {
                    "private" -> row.put("isPrivate", true)
                    "pending" -> row.put("metadataPercentComplete", 0)
                    "replacement" -> row.put("addedDate", 99)
                    "hybrid" -> row.put("magnetLink", original + "&xt=urn:btmh:1220" + "a".repeat(64))
                    else -> row.put("magnetLink", original + "&tr=http%3A%2F%2F127.0.0.1%3A1%2F$reads")
                }
            }
            assertTrue(change, runCatching { reports.snapshotMagnet(job) }.isFailure)
        }
        assertTrue(fixture.writes.isEmpty())
    }

    @Test fun mixedMovesUseNativeRankAndStayInsideTheSelectedQueue() = runBlocking {
        val fixture = Fixture().apply { splitSeed = 'B' }
        val rpc = fixture.client()
        val review = rpc.reviewQueue()
        val queue = review.roster
        assertEquals(listOf(65L, 67L, 66L), queue.rows.map { it.id })
        assertEquals("Seed 1", queue.positionLabel(3))
        withContext(ClientOperationWriteBoundary {}) {
            assertTrue(rpc.moveInQueue(review, queue.rows.last(), BiglyBtQueueMove.FRONT)
                is ClientOperationOutcome.Refused)
            assertTrue(rpc.moveInQueue(review, queue.rows[1], BiglyBtQueueMove.FRONT)
                is ClientOperationOutcome.Verified)
            assertEquals(listOf(67L, 65L, 66L), rpc.reviewQueue().roster.rows.map { it.id })
            assertEquals(listOf("queue-move-top" to 67L), fixture.writes)
        }
    }

    @Test fun separateQueueSettingsPinBothGroupsAndDoNotAuthorizeGlobalMoves() = runBlocking {
        val fixture = Fixture().apply { splitSeed = 'B' }
        val rpc = fixture.client()
        val first = rpc.limits()
        assertEquals(1, first.queue.seedCount)
        assertEquals(2, first.queue.targetPosition(1, BiglyBtQueueMove.BACK))
        assertTrue(first.queue.targetPosition(2, BiglyBtQueueMove.LATER) == null)
        assertTrue(first.queue.targetPosition(3, BiglyBtQueueMove.FRONT) == null)
        val editor = rpc.limitEditor { true }
        fixture.splitSeed = 'A'
        assertTrue(editor.apply(first, BiglyLimit.TOTAL, 6) is SettingEditOutcome.ChangedSinceReview)
        assertTrue(fixture.writes.isEmpty())
        fixture.splitSeed = 'B'
        assertTrue(editor.apply(first, BiglyLimit.TOTAL, 6) is SettingEditOutcome.Verified)
        assertEquals(listOf("active-queue-size" to 6L), fixture.writes)
        fixture.alterSibling = { it.put("queuePosition", 2) }
        assertTrue(runCatching { rpc.limits() }.isFailure)
        fixture.alterSibling = {}
        fixture.wanted[1] = false
        assertTrue(runCatching { rpc.limits() }.isFailure)
    }

    @Test fun mixedRanksAuthorizeLifecycleWithinExactGroups() = runBlocking {
        val hash = "a".repeat(40)
        withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
            for (seed in listOf('A', 'B')) {
                val fixture = Fixture().apply { splitSeed = seed; startedStatus = if (seed == 'A') 6 else 4 }
                val rpc = fixture.client()
                for (start in listOf(true, false)) {
                    val snapshot = rpc.transfers()
                    assertEquals(listOf(1, 1, 2), snapshot.jobs.map { it.splitPosition })
                    assertTrue(snapshot.jobs.all { it.queuePosition == null })
                    val job = snapshot.jobs.first()
                    val client = BiglyBtLifecycleClient(rpc.Reports(snapshot), job)
                    val expected = setOf(ClientCapability.START_STOP, ClientCapability.EXPORT_JOB, ClientCapability.SET_LOCATION) +
                        (if (start) setOf(ClientCapability.REMOVE, ClientCapability.REMOVE_WITH_DATA) else emptySet()) +
                        (if (start && seed == 'B') setOf(ClientCapability.FILE_PRIORITIES) else emptySet())
                    // Files are checked only while the job is not running.
                    assertEquals(if (start) expected + ClientCapability.RECHECK else expected, client.session().capabilities)
                    assertTrue(ClientOperations(client, readbackDelayMillis = 0).setStarted(hash, start)
                        is ClientOperationOutcome.Verified)
                }
                assertEquals(listOf("torrent-start" to 65L, "torrent-stop" to 65L), fixture.writes)
                assertEquals(1, rpc.reviewQueue().roster.seedCount)
                val before = rpc.transfers()
                val client = BiglyBtLifecycleClient(rpc.Reports(before), before.jobs.first())
                fixture.alterSibling = { it.put("queuePosition", 2) }
                val invalid = rpc.transfers()
                assertFalse(invalid.settled(invalid.jobs.first()))
                assertTrue(ClientOperations(client).setStarted(hash, true) is ClientOperationOutcome.Refused)
                fixture.alterSibling = {}
                fixture.wanted[1] = false
                val partial = rpc.transfers()
                assertFalse(partial.settled(partial.jobs.first()))
                assertEquals(2, fixture.writes.size)
            }
        }
    }

    @Test fun mixedDownloadPrioritiesPreserveSelectionAndCheckTheSeedBeforeWriting() = runBlocking {
        val fixture = Fixture().apply { splitSeed = 'B' }
        val rpc = fixture.client()
        val snapshot = rpc.transfers()
        val client = BiglyBtLifecycleClient(rpc.Reports(snapshot), snapshot.jobs.first())
        val ops = ClientOperations(client, readbackDelayMillis = 0)
        val hash = "a".repeat(40)
        assertEquals(setOf(ClientFilePriority.LOW, ClientFilePriority.NORMAL, ClientFilePriority.HIGH),
            client.session().filePriorities)
        withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
            val first = ops.files(hash)
            assertTrue(ops.setReviewedFilePriorities(hash, first, mapOf(1 to ClientFilePriority.SKIP))
                is ClientOperationOutcome.Refused)
            assertTrue(fixture.writes.isEmpty())
            for (band in listOf(ClientFilePriority.HIGH, ClientFilePriority.LOW, ClientFilePriority.NORMAL)) {
                assertTrue(ops.setReviewedFilePriorities(hash, ops.files(hash), mapOf(1 to band))
                    is ClientOperationOutcome.Verified)
                assertEquals(listOf(true, true), fixture.wanted)
                assertEquals(listOf(ClientFilePriority.NORMAL, band), ops.files(hash).map { it.priority })
            }
            fixture.upCap = 1
            assertTrue(ops.setReviewedFilePriorities(hash, first, mapOf(1 to ClientFilePriority.HIGH))
                is ClientOperationOutcome.Refused)
            fixture.upCap = 0
            fixture.splitSeed = 'A'
            assertTrue(ops.setReviewedFilePriorities(hash, first, mapOf(1 to ClientFilePriority.LOW))
                is ClientOperationOutcome.Refused)
            assertEquals(3, fixture.writes.size)
        }
    }

    @Test fun mixedSequentialRequiresAnUncappedStoppedDownloadAndStableGroups() = runBlocking {
        val hash = "a".repeat(40)
        for (case in listOf("download", "seed", "changed", "capped", "active", "partial")) {
            val fixture = Fixture().apply {
                splitSeed = if (case == "seed") 'A' else 'B'
                if (case == "active") started = true
                if (case == "partial") wanted[1] = false
                if (case == "capped") upCap = 1
            }
            val rpc = fixture.client()
            val snapshot = rpc.transfers()
            val job = snapshot.jobs.first()
            val client = BiglyBtLifecycleClient(rpc.Reports(snapshot), job)
            assertEquals(case != "active", snapshot.permitsRemoval(job))
            assertEquals(case in setOf("download", "changed", "partial"), snapshot.permitsPriorities(job))
            if (case == "changed") fixture.splitSeed = 'A'
            var writes = 0
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary { writes++ }) {
                val result = client.changeSequential(hash, true)
                if (case == "download" || case == "partial") {
                    assertTrue(result is ClientOperationOutcome.Verified)
                    val updated = rpc.transfers()
                    val fresh = BiglyBtLifecycleClient(rpc.Reports(updated), updated.jobs.first())
                    assertTrue(fresh.changeSequential(hash, false) is ClientOperationOutcome.Verified)
                    assertEquals(false, fixture.sequential)
                } else assertTrue(case, result is ClientOperationOutcome.Refused)
            }
            assertEquals(if (case == "download" || case == "partial") 2 else 0, writes)
            assertEquals(writes, fixture.writes.size)
        }
    }

    @Test fun wholeSeedsNeedExactSeedStateAndNeverSequential() = runBlocking {
        val hash = "a".repeat(40)
        withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
            for (status in listOf(6, 4, 5)) {
                val fixture = Fixture().apply { seeds = true; startedStatus = status }
                val rpc = fixture.client()
                val snapshot = rpc.transfers()
                val job = snapshot.jobs.first()
                val client = BiglyBtLifecycleClient(rpc.Reports(snapshot), job)
                assertTrue(snapshot.permitsRunControl(job))
                // A stopped finished job can be removed with its files kept.
                assertTrue(snapshot.permitsRemoval(job) && ClientCapability.REMOVE in client.session().capabilities)
                assertTrue(client.sequential(hash) == null)
                for (invalid in listOf(job.copy(forced = true), job.copy(registeredAt = null),
                        job.copy(selectedBytes = null), job.copy(reportedStatus = 6, nativeState = 40))) {
                    assertFalse(snapshot.copy(jobs = listOf(invalid)).permitsRunControl(invalid))
                }
                val mixed = snapshot.copy(jobs = listOf(job, snapshot.jobs.last().copy(selectedCompletedBytes = 0)))
                assertTrue("other jobs do not stand in the way", mixed.permitsRunControl(job))
                val result = ClientOperations(client, readbackAttempts = 1).setStarted(hash, true)
                if (status == 6) assertTrue(result is ClientOperationOutcome.Verified)
                else assertTrue(result is ClientOperationOutcome.Pending)
                assertEquals(listOf("torrent-start" to 65L), fixture.writes)
                val active = rpc.transfers()
                val next = BiglyBtLifecycleClient(rpc.Reports(active), active.jobs.first())
                if (status == 6 || status == 5) {
                    val stop = if (status == 5) {
                        assertTrue(next.waitingSeed)
                        assertTrue(ClientOperations(next).setStarted(hash, true) is ClientOperationOutcome.Refused)
                        ClientOperations(next).stopWaiting(hash)
                    } else ClientOperations(next).setStarted(hash, false)
                    assertTrue(stop is ClientOperationOutcome.Verified)
                    assertEquals("torrent-stop" to 65L, fixture.writes.last())
                }
            }
            val fixture = Fixture().apply { seeds = true }
            val rpc = fixture.client()
            val snapshot = rpc.transfers()
            val client = BiglyBtLifecycleClient(rpc.Reports(snapshot), snapshot.jobs.first())
            fixture.seeds = false
            assertTrue(ClientOperations(client).setStarted(hash, true) is ClientOperationOutcome.Refused)
            assertTrue(fixture.writes.isEmpty())
        }
    }

    @Test fun zeroTotalPermitsOnlyOneIdleFullSelectionDownloadAndNoSlotEdits() = runBlocking {
        for (scenario in listOf("zero", "both", "seed", "mixed", "partial", "inconsistent", "oversize")) {
            val fixture = Fixture().apply {
                active = if (scenario == "inconsistent") 4 else 0
                if (scenario == "both" || scenario == "inconsistent") downloads = 0
                if (scenario == "oversize") downloads = ClientQueueEditor.MAX_SLOTS + 1
                if (scenario == "seed") seeds = true
                if (scenario == "mixed") splitSeed = 'B'
                if (scenario == "partial") wanted[1] = false
            }
            val rpc = fixture.client()
            val allow = scenario == "zero" || scenario == "both"
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                for (start in listOf(true, false)) {
                    val snapshot = rpc.transfers()
                    val client = BiglyBtLifecycleClient(rpc.Reports(snapshot), snapshot.jobs.first())
                    val outcome = ClientOperations(client, readbackDelayMillis = 0).setStarted("a".repeat(40), start)
                    if (!allow) {
                        assertTrue(scenario, outcome is ClientOperationOutcome.Refused)
                        assertTrue(fixture.writes.isEmpty())
                        break
                    }
                    assertTrue(scenario, outcome is ClientOperationOutcome.Verified)
                }
                if (allow) {
                    assertEquals(listOf("torrent-start" to 65L, "torrent-stop" to 65L), fixture.writes)
                    assertTrue(rpc.limits().available(BiglyLimit.DOWNLOADS).isEmpty())
                }
            }
        }
    }

    @Test fun lifecycleRequiresAnExactIdleRosterAndOnlyTheSelectedJobCanChange() = runBlocking {
        val fixture = Fixture()
        val rpc = fixture.client()
        val hash = "a".repeat(40)
        var boundaries = 0
        withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary { boundaries++ }) {
            for (start in listOf(true, false)) {
                val snapshot = rpc.transfers()
                val target = snapshot.jobs.first()
                val client = BiglyBtLifecycleClient(rpc.Reports(snapshot), target)
                val session = client.session()
                assertEquals(if (start) setOf(ClientCapability.START_STOP, ClientCapability.FILE_PRIORITIES,
                    ClientCapability.REMOVE, ClientCapability.REMOVE_WITH_DATA, ClientCapability.RECHECK, ClientCapability.EXPORT_JOB, ClientCapability.SET_LOCATION)
                    else setOf(ClientCapability.START_STOP, ClientCapability.EXPORT_JOB, ClientCapability.SET_LOCATION), session.capabilities)
                assertTrue(ClientFilePriority.SKIP in session.filePriorities)
                if (!start) assertTrue(!snapshot.permitsLifecycle(snapshot.jobs.last()))
                val result = ClientOperations(client, readbackDelayMillis = 0).setStarted(hash, start)
                assertTrue(result is ClientOperationOutcome.Verified)
                assertEquals(start, rpc.transfers().jobs.first().lifecycleState.started)
            }
        }
        assertEquals(2, boundaries)
        assertEquals(listOf("torrent-start" to 65L, "torrent-stop" to 65L), fixture.writes)
    }

    @Test fun onlyAStoppedExactRemovalWithCompactedSurvivorsCanBeVerified() = runBlocking {
        for (condition in listOf("lost", "ignored", "bystander", "session", "registration", "ok")) {
            val wire = Fixture(lostAcknowledgement = condition == "lost", changeBystander = condition == "bystander")
            val rpc = wire.client()
            val roster = rpc.transfers()
            val reports = rpc.Reports(roster)
            val hash = "a".repeat(40)
            val client = BiglyBtLifecycleClient(reports, roster.jobs.first())
            val ops = ClientOperations(client, readbackAttempts = 2, readbackDelayMillis = 0)
            wire.ignoreLifecycle = condition == "ignored"
            if (condition == "session") wire.challenge = "changed-session"
            if (condition == "registration") wire.registrationTime++
            val outcome = withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                ops.remove(hash, false)
            }
            when (condition) {
                "session", "registration" -> {
                    assertTrue(outcome is ClientOperationOutcome.Refused)
                    assertTrue(wire.writes.isEmpty())
                    continue
                }
                "ok" -> {
                    assertTrue(outcome is ClientOperationOutcome.Verified)
                    assertTrue(!reports.containsTransfer(hash))
                    assertTrue(ops.remove(hash, false) is ClientOperationOutcome.Refused)
                }
                "ignored" -> assertTrue(outcome is ClientOperationOutcome.Pending)
                else -> assertTrue(outcome is ClientOperationOutcome.Uncertain)
            }
            assertEquals(listOf("torrent-remove" to 65L), wire.writes)
        }
    }

    @Test fun filesAreDeletedOnlyFromTheReviewedFolderAndNeverWhenAnotherJobUsesThem() = runBlocking {
        val hash = "a".repeat(40)
        for (case in listOf("own", "shared", "moved", "unreadable")) {
            val wire = Fixture().apply {
                folders = if (case == "shared") emptyMap() else mapOf('A' to "/fixture/a", 'B' to "/fixture/b", 'C' to "/fixture/c")
                if (case == "unreadable") {
                    folders = mapOf('A' to "/fixture/a", 'B' to "/fixture", 'C' to "/fixture/c")
                    alterSibling = { it.remove("files") }
                }
            }
            val rpc = wire.client()
            val roster = rpc.transfers()
            val client = BiglyBtLifecycleClient(rpc.Reports(roster), roster.jobs.first())
            assertTrue(ClientCapability.REMOVE_WITH_DATA in client.session().capabilities)
            val folder = requireNotNull(client.torrent(hash)?.downloadDirectory)
            if (case == "own") {
                val space = requireNotNull(ClientPayloadOverlap.space(client.payloadInventory, hash))
                assertEquals(2, space.files)
                assertTrue(space.complete && space.users.isEmpty())
            }
            val outcome = withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                ClientOperations(client, readbackAttempts = 2, readbackDelayMillis = 0)
                    .removeReviewedPayload(hash, if (case == "moved") "/fixture/elsewhere" else folder)
            }
            if (case == "own") {
                assertTrue("$outcome", outcome is ClientOperationOutcome.Pending && outcome.registrationAbsent)
                assertEquals(true, wire.deletedData)
            } else {
                assertTrue("$case $outcome", outcome is ClientOperationOutcome.Refused)
                assertTrue(wire.writes.isEmpty())
                if (case == "shared") assertEquals(ClientPayloadOverlap.SHARED, (outcome as ClientOperationOutcome.Refused).reason)
            }
        }
    }

    @Test fun lostReplyAndAnIgnoredWriteAreNeverReplayedOrCalledVerified() = runBlocking {
        for (lost in listOf(true, false)) {
            val fixture = Fixture(lostAcknowledgement = lost).apply { ignoreLifecycle = !lost }
            val rpc = fixture.client()
            val snapshot = rpc.transfers()
            val client = BiglyBtLifecycleClient(rpc.Reports(snapshot), snapshot.jobs.first())
            val outcome = withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                ClientOperations(client, readbackAttempts = 2, readbackDelayMillis = 0).setStarted("a".repeat(40), true)
            }
            assertTrue(if (lost) outcome is ClientOperationOutcome.Uncertain else outcome is ClientOperationOutcome.Pending)
            assertEquals(listOf("torrent-start" to 65L), fixture.writes)
        }
    }

    @Test fun ambiguousCoreStateReplacementAndStaleSessionCannotAuthorizeStart() = runBlocking {
        val fixture = Fixture()
        val rpc = fixture.client()
        val snapshot = rpc.transfers()
        val job = snapshot.jobs.first()
        for (invalid in listOf(job.copy(nativeState = 65), job.copy(nativeState = null), job.copy(forced = true),
                job.copy(hasError = true), job.copy(selectedBytes = 0), job.copy(selectedCompletedBytes = 100))) {
            assertTrue(!snapshot.copy(jobs = listOf(invalid)).permitsLifecycle(invalid))
        }
        val partial = job.copy(selectedBytes = 50)
        val partialRoster = snapshot.copy(jobs = listOf(partial))
        assertTrue(partialRoster.permitsLifecycle(partial) && partialRoster.permitsSelection(partial))
        assertTrue("skipped files do not keep a job in the list", partialRoster.permitsRemoval(partial))
        val failed = job.copy(hasError = true, nativeState = 100)
        assertTrue(snapshot.copy(jobs = listOf(failed)).permitsRemoval(failed))
        assertFalse(snapshot.copy(jobs = listOf(failed), instance = null).permitsRemoval(failed))
        val ops = ClientOperations(BiglyBtLifecycleClient(rpc.Reports(snapshot), job))
        assertTrue(ops.setStarted("a".repeat(40), true) is ClientOperationOutcome.Refused)
        withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
            fixture.registrationTime++
            assertTrue(ops.setStarted("a".repeat(40), true) is ClientOperationOutcome.Refused)
            fixture.registrationTime--
            fixture.challenge = "different-session"
            assertTrue(ops.setStarted("a".repeat(40), true) is ClientOperationOutcome.Refused)
        }
        assertTrue(fixture.writes.isEmpty())
    }

    @Test fun skipUsesOnlyTheKeepBytesKeyReadsBackAndKeepsOneFileWanted() = runBlocking {
        val fixture = Fixture()
        val rpc = fixture.client()
        val snapshot = rpc.transfers()
        val client = BiglyBtLifecycleClient(rpc.Reports(snapshot), snapshot.jobs.first())
        val ops = ClientOperations(client, readbackDelayMillis = 0)
        val hash = "a".repeat(40)
        val review = ops.files(hash)
        withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
            val skipAll = mapOf(0 to ClientFilePriority.SKIP, 1 to ClientFilePriority.SKIP)
            assertTrue(ops.setReviewedFilePriorities(hash, review, skipAll) is ClientOperationOutcome.Refused)
            fixture.completed = 1
            assertTrue(ops.setReviewedFilePriorities(hash, ops.files(hash), mapOf(1 to ClientFilePriority.SKIP))
                is ClientOperationOutcome.Refused)
            fixture.completed = 0
            assertTrue(fixture.writes.isEmpty())
            assertTrue(ops.setReviewedFilePriorities(hash, review, mapOf(1 to ClientFilePriority.SKIP))
                is ClientOperationOutcome.Verified)
            assertEquals(listOf(true, false), fixture.wanted)
            val skipped = ops.files(hash)
            assertEquals(ClientFilePriority.SKIP, skipped[1].priority)
            // A later review of the skipped file adds it back with an explicit band.
            assertTrue(ops.setReviewedFilePriorities(hash, skipped, mapOf(1 to ClientFilePriority.HIGH))
                is ClientOperationOutcome.Verified)
            assertEquals(listOf(true, true), fixture.wanted)
            assertEquals(listOf(0, 1), fixture.bands)
            // A stale review of the old selection cannot write.
            assertTrue(ops.setReviewedFilePriorities(hash, skipped, mapOf(0 to ClientFilePriority.LOW))
                is ClientOperationOutcome.Refused)
            assertEquals(2, fixture.writes.size)
            // An acknowledged write that BiglyBT ignores is never called verified.
            fixture.ignoreSelection = true
            assertTrue(ops.setReviewedFilePriorities(hash, ops.files(hash), mapOf(0 to ClientFilePriority.SKIP))
                is ClientOperationOutcome.Pending)
            assertEquals(3, fixture.writes.size)
        }
    }

    @Test fun priorityEditChecksUntouchedFilesAndNeverReplaysALostReply() = runBlocking {
        for (lost in listOf(true, false)) {
            val fixture = Fixture(lostAcknowledgement = lost)
            val rpc = fixture.client()
            val snapshot = rpc.transfers()
            val client = BiglyBtLifecycleClient(rpc.Reports(snapshot), snapshot.jobs.first())
            val ops = ClientOperations(client, readbackDelayMillis = 0)
            val hash = "a".repeat(40)
            val review = ops.files(hash)
            val change = mapOf(1 to ClientFilePriority.HIGH)
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                assertTrue(ops.setFilePriorities(hash, change) is ClientOperationOutcome.Refused)
                fixture.bands[0] = -1
                assertTrue(ops.setReviewedFilePriorities(hash, review, change) is ClientOperationOutcome.Refused)
                fixture.bands[0] = 0
                assertTrue(fixture.writes.isEmpty())
                val result = ops.setReviewedFilePriorities(hash, review, change)
                if (lost) assertTrue(result is ClientOperationOutcome.Uncertain)
                else assertTrue(result is ClientOperationOutcome.Verified)
                assertEquals(listOf("torrent-set" to 65L), fixture.writes)
                assertEquals(listOf(0, 1), fixture.bands)
            }
        }
    }

    private fun document(extra: String = "", privateFlag: String = ""): ClientAddSource.TorrentFile {
        val info = "d6:lengthi100e4:name9:plain.bin12:piece lengthi16384e6:pieces20:" +
            "a".repeat(20) + privateFlag + "e"
        return ClientAddSource.TorrentFile(("d4:info" + info + extra + "e").toByteArray())
    }

    @Test fun addOnlyAcceptsAnExplicitPlainPublicDocumentInAnOwnedStoppedSession() = runBlocking {
        val fixture = Fixture()
        val rpc = fixture.client()
        val instance = requireNotNull(rpc.transfers().instance)
        var enabled = true
        val client = rpc.AddClient(instance) { enabled }
        val ops = ClientOperations(client)
        val file = document()
        val request = ClientAddRequest(file, "/fixture/payload", false)
        assertTrue(ops.add(request.copy(directory = null)) is ClientOperationOutcome.Refused)
        assertEquals(null, BiglyBtAddPlan.review(document("4:vuzede"), request.directory))
        assertEquals(null, BiglyBtAddPlan.review(document(privateFlag = "7:privatei1e"), request.directory))
        for (path in listOf("/", "/a/../b", "/folder//a", "/a/.", "/a/", "/one\"two", "/one\u202Etwo", "/one /two\u0000"))
            assertEquals(null, BiglyBtAddPlan.review(file, path))
        enabled = false
        assertTrue(ops.add(request) is ClientOperationOutcome.Refused)
        enabled = true
        fixture.challenge = "changed"
        assertTrue(ops.add(request) is ClientOperationOutcome.Refused)
        assertTrue(fixture.writes.isEmpty())
    }

    @Test fun addSuggestsTheReportedDefaultAndTheFoldersJobsWereAddedTo() = runBlocking {
        val fixture = Fixture()
        val rpc = fixture.client()
        val client = rpc.AddClient(requireNotNull(rpc.transfers().instance)) { true }
        assertEquals("/fixture/default", client.session().defaultDownloadDirectory)
        // A has two files in its own root; B and C are single files.
        fixture.folders = mapOf('A' to "/fixture/shows/Synthetic A")
        assertEquals(listOf("/fixture/shows", "/fixture/payload", "/fixture/payload"), client.transferFolders())
        // A renamed root, a single file in a folder of its own name and a folder Add refuses are all left out.
        fixture.folders = mapOf('A' to "/fixture/shows/Renamed", 'B' to "/fixture/Synthetic B", 'C' to "/fixture/\"tv\"")
        assertEquals(emptyList<String>(), client.transferFolders())
        for (unusable in listOf(null, "", "relative", "/fixture/\"tv\"")) {
            fixture.defaultFolder = unusable
            assertEquals(null, client.session().defaultDownloadDirectory)
        }
        fixture.defaultFolderFails = true
        assertTrue(ClientCapability.ADD_TO_DIRECTORY in client.session().capabilities)
        assertTrue(fixture.writes.isEmpty())
    }

    @Test fun missingOrAmbiguousAcknowledgementCannotAdoptAnotherRegistrationOrRetry() = runBlocking {
        for (lost in listOf(false, true)) {
            val fixture = Fixture(lostAcknowledgement = lost)
            val rpc = fixture.client()
            val client = rpc.AddClient(requireNotNull(rpc.transfers().instance)) { true }
            val ops = ClientOperations(client)
            val file = document()
            val request = ClientAddRequest(file, "/fixture/payload", false)
            assertTrue(ops.add(request) is ClientOperationOutcome.Uncertain)
            assertTrue(!client.ownsAttempt(file.infoHash))
            assertTrue(runCatching { client.torrent(file.infoHash) }.isFailure)
            assertTrue(ops.add(request) is ClientOperationOutcome.Refused)
            assertEquals(listOf("torrent-add" to 1L), fixture.writes)
        }
    }

    /** O122: a snapshot's definitions go to BiglyBT one by one, each confirmed as its own registration, and never twice. */
    @Test fun aSnapshotIsRestoredOneConfirmedRegistrationAtATime() = runBlocking {
        fun file(name: String, private: Boolean = false) = ("d4:infod6:lengthi100e4:name${name.length}:$name" +
            "12:piece lengthi16384e6:pieces20:" + "a".repeat(20) + (if (private) "7:privatei1e" else "") + "ee").toByteArray()
        val files = listOf(file("one.bin"), file("two.bin"), file("secret.bin", private = true))
        val previews = files.map(TorrentMetainfoReader::preview)
        val archive = SnapshotManifestV1.decode(SnapshotManifestV1.encode(SnapshotManifestV1.Manifest("chunks-android",
            "2026-12-24T00:00:00Z", SnapshotManifestV1.Source.LOCAL, previews.map {
                SnapshotManifestV1.Item(it.infoHashV1, it.name, SnapshotManifestV1.Recovery.METAINFO) }.sortedBy { it.infoHashV1 }),
            previews.zip(files).associate { (preview, bytes) -> preview.infoHashV1 to bytes }))
        fun restore(fixture: Fixture): Pair<List<String>, ClientOperations> {
            val ops = ClientOperations(BiglyBackupClient(fixture.client()) { true }, 2, 1)
            val lines = mutableListOf<String>()
            runBlocking {
                val plan = ClientBackupPlan.read(archive, ops)
                assertEquals(3, plan.missing.size)
                assertEquals("/fixture/payload", plan.defaultDirectory)
                restoreBackupTo(io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner(), ops, "b".repeat(64),
                    plan, listOf(2, 0, 1).map { previews[it].infoHashV1 }, "/fixture/payload", { _, _ -> true }, { true }) { lines += it.text }
            }
            return lines to ops
        }
        val fixture = Fixture().apply { accepts = true; defaultFolder = "/fixture/payload" }
        val (lines, ops) = restore(fixture)
        assertTrue(lines[0], lines[0].startsWith("Not changed. BiglyBT takes only public v1 definitions"))
        assertEquals(listOf("Added stopped", "Added stopped"), lines.drop(1))
        assertEquals(listOf("one.bin", "two.bin"), fixture.accepted.values.map { it.preview.name })
        assertEquals(1, ClientBackupPlan.read(archive, ops).missing.size)
        // A lost reply ends the run after one request.
        val lost = Fixture(lostAcknowledgement = true).apply { defaultFolder = "/fixture/payload" }
        assertTrue(restore(lost).first.last().startsWith("Not confirmed. The restore stopped here"))
        assertEquals(listOf("torrent-add" to 1L), lost.writes)
        // Jobs that run keep running beside a restore.
        val running = Fixture().apply { accepts = true; started = true; defaultFolder = "/fixture/payload" }
        assertEquals(listOf("Added stopped", "Added stopped"), restore(running).first.drop(1))
        assertEquals(listOf("torrent-add", "torrent-add"), running.writes.map { it.first })
    }

    /** O027: BiglyBT takes only files, also while other jobs run. An item is sent once. */
    @Test fun aFeedItemIsSentOnceToTheReportedFolderBesideRunningJobs() {
        val fixture = Fixture(lostAcknowledgement = true)
        fixture.defaultFolder = "/fixture/payload"
        val credentials = RemoteCredentials("https://example.invalid/transmission/rpc", "fixture", "ephemeral")
        val rig = io.github.gamesbyian.chunks.AdditionalFeedRig(io.github.gamesbyian.chunks.AdditionalFeedRig.profile(
            io.github.gamesbyian.chunks.model.RemoteBackendKind.BIGLYBT, credentials))
        try {
            rig.check(bigly = fixture::client)
            val file = document()
            rig.entries = listOf(rig.magnet("d".repeat(40)), rig.document(file.bytes))
            fixture.started = true
            rig.check(bigly = fixture::client)
            assertEquals(listOf("torrent-add" to 1L), fixture.writes)
            assertEquals(setOf(file.infoHash), rig.states().keys)
            rig.check(bigly = fixture::client)
            assertEquals("a lost reply is never sent again", 1, fixture.writes.size)
            assertEquals(io.github.gamesbyian.chunks.discovery.FeedAutoIntake.State.UNCERTAIN, rig.states()[file.infoHash])
        } finally { rig.close() }
    }

    /** O043: BiglyBT counts KiB, and its running jobs do not stand in the way of a timed limit ending. */
    @Test fun aTimedOverallLimitGoesBackOnceWithTheSharedPass() = runBlocking {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = io.github.gamesbyian.chunks.TimedLimits.Store(context)
        assertTrue(store.reset())
        val fixture = Fixture()
        val rpc = fixture.client()
        val client = io.github.gamesbyian.chunks.OverallRateClient.biglyBt(rpc)
        val before = rpc.limits()
        val earlier = before[BiglyLimit.UPLOAD]
        val rates = requireNotNull(io.github.gamesbyian.chunks.OverallRateClient.rates(before))
        val set = rpc.limitEditor { true }.apply(before, BiglyLimit.UPLOAD, 41) as SettingEditOutcome.Verified
        val target = io.github.gamesbyian.chunks.TimedSwitchTarget("bigly-timed", "binding")
        org.junit.Assert.assertNull(io.github.gamesbyian.chunks.TimedLimits.recordOverall(context, target, BandwidthField.UPLOAD, rates, 41 * 1024, 1_000,
            io.github.gamesbyian.chunks.OverallRateClient.rates(set.observed)))
        fixture.started = true
        val timed = requireNotNull(store.limitsOrNull()).single()
        val now = timed.endsAtMillis
        assertFalse("another owner sends nothing", io.github.gamesbyian.chunks.TimedLimits.end(context, timed, now, { false }, client))
        // A job that moves between the last two reads: nothing is sent, and the end stays due.
        val held = requireNotNull(store.limitsOrNull()).single()
        val busy = object : TorrentClient by client {
            override suspend fun setNativeBandwidth(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget) {
                fixture.alterSibling = { it.put("addedDate", 99) }
                client.setNativeBandwidth(reviewed, field, target)
            }
        }
        assertFalse(io.github.gamesbyian.chunks.TimedLimits.end(context, held, held.nextTryMillis, { true }, busy))
        assertEquals(1, fixture.writes.size)
        fixture.alterSibling = {}
        val waiting = requireNotNull(store.limitsOrNull()).single()
        assertFalse(waiting.sent)
        assertTrue(io.github.gamesbyian.chunks.TimedLimits.end(context, waiting, waiting.nextTryMillis, { true }, client))
        assertEquals(listOf("speed-limit-up" to 41L, "speed-limit-up" to earlier), fixture.writes)
        assertTrue(requireNotNull(store.limitsOrNull()).isEmpty())
        assertEquals("The earlier limit is back.", store.results().single().text)
    }

    /** O035/O044: only the consented Stop, once, after a whole window without progress, also beside another running job. */
    @Test fun aStalledDownloadIsStoppedOnceAlsoBesideAnotherRunningJob() = runBlocking {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = io.github.gamesbyian.chunks.RemoteStallStore(context)
        val hash = "a".repeat(40)
        for (other in listOf(true, false)) {
            val fixture = Fixture()
            fixture.started = true
            fixture.idleRates = true
            if (other) fixture.alterSibling = { it.put("status", 4).put("status.biglybt", 50) }
            val profile = "bigly-stall-$other"
            assertTrue(store.arm(io.github.gamesbyian.chunks.RemoteStallWatch(profile, "binding", hash,
                io.github.gamesbyian.chunks.RemoteStallAction.STOP), 1))
            var now = 1_000L
            suspend fun tick(owner: Boolean = true) = io.github.gamesbyian.chunks.RemoteStallRecovery.tick(context, profile, "binding", { owner },
                store = store, elapsed = { now }, clock = { now }, reserve = { AutoCloseable { } }) {
                ClientOperations(io.github.gamesbyian.chunks.BiglyStallClient(fixture.client()), readbackAttempts = 1)
            }
            tick()
            repeat(9) { now += 60_000; assertFalse(tick()) }
            assertTrue(fixture.writes.isEmpty())
            now += 60_000
            assertFalse(tick(owner = false))
            tick()
            assertEquals(listOf("torrent-stop" to 65L), fixture.writes)
            assertEquals(io.github.gamesbyian.chunks.RemoteStallWatch.State.DONE, store.find(profile, hash)?.state)
            now += 24 * 60 * 60_000L
            assertFalse("a used consent never acts again", tick())
        }
    }

    @Test fun torrentSetCannotClearCapsEvenIfTheyAppearAfterReview() = runBlocking {
        for (value in listOf(51237, -1, "0", null, false)) for (down in listOf(true, false)) {
            val fixture = Fixture()
            val rpc = fixture.client()
            val before = rpc.transfers()
            val hash = "a".repeat(40)
            if (down) fixture.downCap = value else fixture.upCap = value
            val after = rpc.transfers()
            assertFalse(after.permitsSelection(after.jobs.first()))
            assertTrue(after.permitsLifecycle(after.jobs.first()))
            for (snapshot in listOf(before, after)) {
                val client = BiglyBtLifecycleClient(rpc.Reports(snapshot), snapshot.jobs.first())
                assertEquals(snapshot === after, client.rateLimitsBlockSelection(hash))
                withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary { error("unexpected lease") }) {
                    assertTrue(client.changeSequential(hash, true) is ClientOperationOutcome.Refused)
                    try {
                        client.setFilePriorities(hash, mapOf(0 to ClientFilePriority.HIGH)) { true }
                        fail("No priority edit may clear a transfer rate")
                    } catch (_: ClientRefusedException) {}
                }
            }
            assertTrue(fixture.writes.isEmpty())
        }
    }

    @Test fun sequentialRequiresNativeFlagExactReviewAndIndependentQueueReadback() = runBlocking {
        for (case in listOf("on", "off", "missing", "string", "active", "stale", "ignored", "lost", "changed")) {
            val fixture = Fixture(lostAcknowledgement = case == "lost", changeBystander = case == "changed")
            fixture.sequential = when (case) {
                "missing" -> null
                "string" -> "false"
                else -> case == "off"
            }
            val rpc = fixture.client()
            val snapshot = rpc.transfers()
            val client = BiglyBtLifecycleClient(rpc.Reports(snapshot), snapshot.jobs.first())
            val hash = "a".repeat(40)
            val desired = case != "off"
            if (case == "stale") fixture.registrationTime++
            fixture.started = case == "active"
            fixture.ignoreSelection = case == "ignored"
            assertTrue(client.changeSequential(hash, desired) is ClientOperationOutcome.Refused)
            var leases = 0
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary { leases++ }) {
                assertTrue(client.changeSequential("b".repeat(40), desired) is ClientOperationOutcome.Refused)
                val result = client.changeSequential(hash, desired)
                when (case) {
                    "stale", "active", "missing", "string" -> assertTrue(result is ClientOperationOutcome.Refused)
                    "lost" -> assertTrue(result is ClientOperationOutcome.Uncertain)
                    "ignored", "changed" -> assertTrue(result is ClientOperationOutcome.Pending)
                    else -> {
                        assertTrue(result is ClientOperationOutcome.Verified)
                        assertEquals(desired, fixture.sequential)
                    }
                }
                assertEquals(if (result is ClientOperationOutcome.Refused) 0 else 1, leases)
                assertEquals(leases, fixture.writes.size)
            }
        }
    }

    private class Fixture(val lostAcknowledgement: Boolean = false, val changeBystander: Boolean = false,
        val firstActive: Boolean = false) {
        private val order = mutableListOf('A', 'B', 'C')
        val details = JSONObject().put("peer-port", 61737).put("peer-port-random-on-start", false)
            .put("encryption", "preferred").put("dht-enabled", true)
            .put("seedRatioLimited", true).put("seedRatioLimit", 1.5)
        val writes = mutableListOf<Pair<String, Long>>()
        var fileFactsReads = 0
            private set
        /** Documents this client really takes, by the letter of their row. */
        var accepts = false
        val accepted = LinkedHashMap<Char, ClientAddSource.TorrentFile>()
        var peerCase = "ok"
        var alterSibling: (JSONObject) -> Unit = {}
        var changedDuringSelectedRead = false
        var challenge = "fixture-challenge"
        var active = 4L
        var downloads = 4L
        var downloadRate = 0L
        var uploadRate = 0L
        var missingRate = false
        var autoStart: Any = true
        var suffix = false
        var received: Any = 900
        var started = false
        var idleRates = false
        var splitSeed: Char? = null
        var defaultFolder: String? = "/fixture/default"
        var defaultFolderFails = false
        var folders = emptyMap<Char, String>()
        var seeds = false
        var startedStatus = 4
        var downCap: Any? = 0
        var upCap: Any? = 0
        var sequential: Any? = false
        var registrationTime = 1L
        var ignoreLifecycle = false
        var deletedData: Boolean? = null
        val bands = mutableListOf(0, 0)
        val wanted = mutableListOf(true, true)
        var ignoreSelection = false
        var completed = 0
        /** Names that something else on the server already has: BiglyBT refuses one and may still answer success. */
        var taken = emptySet<String>()
        var titleA = "Synthetic A"
        val names = mutableListOf("file0", "file1")
        var filled = false

        fun client() = BiglyBtRpc(RemoteCredentials("https://example.invalid/transmission/rpc", "fixture", "ephemeral"),
            TransmissionReadOnlyRpc.Wire { request ->
                val body = JSONObject(request.body.toString(Charsets.UTF_8))
                val method = body.getString("method")
                val tag = body.getInt("tag")
                val args = body.getJSONObject("arguments")
                when {
                    request.authorization == null -> TransmissionReadOnlyRpc.Response(401,
                        mapOf("WWW-Authenticate" to listOf("Basic realm=\"fixture\"")), "")
                    request.csrfSession == null -> TransmissionReadOnlyRpc.Response(409,
                        mapOf("X-Transmission-Session-Id" to listOf(challenge)), "")
                    method == "session-get" && defaultFolderFails && args.getJSONArray("fields").toString() == "[\"download-dir\"]" ->
                        throw IOException("Fixture read lost")
                    method == "session-get" && tag != 1 -> reply(tag, JSONObject(details.toString())
                        .put("download-queue-size", downloads).put("active-queue-size", active)
                        .put("download-queue-enabled", downloads > 0).put("seed-queue-size", downloads - active)
                        .put("start-added-torrents", autoStart).put("rename-partial-files", suffix)
                        .put("download-dir", defaultFolder).put("peer-limit-global", 400).put("peer-limit-per-torrent", 80)
                        .put("speed-limit-up", uploadRate).put("speed-limit-up-enabled", uploadRate > 0)
                        .put("speed-limit-down", if (downloadRate == 0L) 92L else downloadRate)
                        .apply { if (!missingRate) put("speed-limit-down-enabled", downloadRate > 0) })
                    method == "session-stats" -> {
                        assertEquals("[\"cumulative-stats\"]", args.getJSONArray("fields").toString())
                        reply(tag, JSONObject().put("cumulative-stats",
                            JSONObject().put("downloadedBytes", received).put("uploadedBytes", 70)))
                    }
                    method == "session-set" -> {
                        assertEquals(1, args.length())
                        if (args.has("start-added-torrents") || args.has("rename-partial-files")) {
                            val key = args.keys().next()
                            val target = args.get(key) as Boolean
                            if (key == "start-added-torrents") autoStart = target else suffix = target
                            writes += key to if (target) 1L else 0L
                        } else if (args.has("seedRatioLimit")) {
                            val native = (args.get("seedRatioLimit") as Number).toFloat()
                            details.put("seedRatioLimit", native.toDouble()).put("seedRatioLimited", native > 0)
                            writes += "seedRatioLimit" to Math.round(native * 100.0)
                        } else if (args.has("speed-limit-down")) {
                            downloadRate = args.getLong("speed-limit-down")
                            writes += "speed-limit-down" to downloadRate
                        } else if (args.has("speed-limit-up")) {
                            uploadRate = args.getLong("speed-limit-up")
                            writes += "speed-limit-up" to uploadRate
                        } else if (args.has("peer-port")) {
                            details.put("peer-port", args.getLong("peer-port"))
                            writes += "peer-port" to args.getLong("peer-port")
                        } else if (args.has("encryption")) {
                            details.put("encryption", args.getString("encryption"))
                            writes += "encryption" to if (args.getString("encryption") == "required") 1L else 0L
                        } else if (args.has("download-dir")) {
                            defaultFolder = args.getString("download-dir")
                            writes += "download-dir" to 1L
                        } else {
                            active = args.getLong("active-queue-size")
                            writes += "active-queue-size" to active
                        }
                        if (lostAcknowledgement) throw IOException("Lost write reply")
                        reply(tag, JSONObject())
                    }
                    method == "session-get" -> reply(tag, JSONObject("""{
                        "biglybt-version":"4.2.0.0","version":"1.3.3","rpc-version":17,"az-rpc-version":8}"""))
                    method == "torrent-get" -> {
                        val ids = args.optJSONArray("ids")
                        val rows = order.mapIndexed { index, name -> row(name, index + 1) }.filter {
                            ids == null || (ids.length() == 1 && ids.getLong(0) == it.getLong("id"))
                        }
                        if (args.has("peer-fields")) {
                            assertEquals("[65]", ids.toString())
                            assertEquals(listOf("isIncoming", "isDownloadingFrom", "isUploadingTo", "isUTP"),
                                (0..3).map { args.getJSONArray("peer-fields").getString(it) })
                            assertEquals(4, args.getJSONArray("peer-fields").length())
                            val peer = JSONObject().put("isIncoming", true).put("isUTP", true)
                                .put("isUploadingTo", false).put("isDownloadingFrom", true)
                            if (peerCase == "invalid") peer.put("isIncoming", 1)
                            if (peerCase == "extra") peer.put("address", "fixture")
                            rows.single().put("peers", JSONArray().put(peer)).put("seeders", 1)
                                .put("leechers", 0).put("peersConnected", if (peerCase == "count") 2 else 1)
                        }
                        val document = accepted[rows.singleOrNull()?.getLong("id")?.toInt()?.toChar()]
                        val readsFiles = ids != null && args.getJSONArray("fields").toString().contains("fileStats")
                        if (readsFiles) fileFactsReads++
                        if (readsFiles && document != null) {
                            rows.single().put("files", JSONArray().put(JSONObject().put("name", document.preview.name)
                                .put("length", document.preview.sizeBytes).put("bytesCompleted", 0)))
                                .put("fileStats", JSONArray().put(JSONObject().put("priority", 0).put("bytesCompleted", 0).put("wanted", true)))
                                .put("priorities", JSONArray().put(0))
                        } else if (readsFiles) {
                            rows.single().put("files", JSONArray(bands.indices.map {
                                JSONObject().put("name", names.getOrElse(it) { _ -> "file$it" }).put("length", if (bands.size == 1) 100 else 50)
                                    .put("bytesCompleted", if (filled) 50 else if (it == 1) completed else 0)
                            })).put("fileStats", JSONArray(bands.map {
                                JSONObject().put("priority", it)
                            }.mapIndexed { index, stat -> stat.put("bytesCompleted", if (filled) 50 else if (index == 1) completed else 0) }.mapIndexed { index, stat -> stat.put("wanted", wanted[index]) }))
                                .put("wanted", JSONArray(wanted)).put("priorities", JSONArray(bands))
                        }
                        rows.firstOrNull { it.getLong("id") == 66L }?.let(alterSibling)
                        if (started) rows.first().put("status", startedStatus)
                            .put("status.biglybt", when (startedStatus) { 6 -> 60; 5 -> 40; else -> 50 })
                        if (changedDuringSelectedRead && ids != null) rows.single().put("addedDate", 2)
                        if (changeBystander && writes.isNotEmpty()) rows.single {
                            it.getLong("id") == 'B'.code.toLong()
                        }.put("uploadedEver", 1).put("name", "Changed sibling")
                        reply(tag, JSONObject().put("torrents", JSONArray(rows)))
                    }
                    method == "torrent-add" -> {
                        writes += method to 1L
                        assertEquals(true, args.getBoolean("paused"))
                        assertEquals("/fixture/payload", args.getString("download-dir"))
                        if (lostAcknowledgement) throw IOException("Lost Add reply")
                        if (accepts) {
                            val file = ClientAddSource.TorrentFile(java.util.Base64.getDecoder().decode(args.getString("metainfo")))
                            val letter = 'D' + accepted.size
                            accepted[letter] = file
                            order += letter
                            return@Wire reply(tag, JSONObject().put("torrent-added", JSONObject().put("id", letter.code)
                                .put("name", file.preview.name).put("hashString", file.infoHash)))
                        }
                        reply(tag, JSONObject().put("torrent-duplicate", JSONObject().put("id", 1)))
                    }
                    method == "torrent-set" -> {
                        assertEquals("[65]", args.getJSONArray("ids").toString())
                        assertTrue(!args.has("files-unwanted") && !args.has("files-delete"))
                        writes += method to 65L
                        if (args.has("sequential")) {
                            assertEquals(2, args.length())
                            if (!ignoreSelection) sequential = args.getBoolean("sequential")
                        }
                        args.optJSONArray("files")?.getJSONObject(0)?.let { change ->
                            assertEquals(2, args.length())
                            if (change.getString("name") !in taken) names[change.getInt("index")] =
                                names[change.getInt("index")].substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" } + change.getString("name")
                        }
                        fun indices(key: String) = args.optJSONArray(key)?.let { list ->
                            List(list.length()) { list.getInt(it) } } ?: emptyList()
                        if (!ignoreSelection) {
                            indices("files-dnd").forEach { wanted[it] = false }
                            indices("files-wanted").forEach { wanted[it] = true }
                        }
                        listOf("priority-low" to -1, "priority-normal" to 0, "priority-high" to 1).forEach { (key, level) ->
                            indices(key).forEach { bands[it] = level }
                        }
                        if (lostAcknowledgement) throw IOException("Lost priority reply")
                        reply(tag, JSONObject())
                    }
                    method == "torrent-rename-path" -> {
                        assertEquals("[65]", args.getJSONArray("ids").toString())
                        writes += method to 65L
                        titleA = args.getString("name")
                        if (titleA in taken) return@Wire TransmissionReadOnlyRpc.Response(200, emptyMap(),
                            JSONObject().put("tag", tag).put("result", "error: target already exists").toString())
                        folders = folders + ('A' to folders.getValue('A').substringBeforeLast('/') + "/" + titleA)
                        reply(tag, JSONObject())
                    }
                    method == "torrent-set-location" -> {
                        assertEquals("[65]", args.getJSONArray("ids").toString())
                        writes += method to if (args.getBoolean("move")) 1L else 0L
                        folders = folders + ('A' to args.getString("location"))
                        reply(tag, JSONObject())
                    }
                    method == "torrent-remove" -> {
                        assertEquals(2, args.length())
                        deletedData = args.getBoolean("delete-local-data")
                        assertEquals("[65]", args.getJSONArray("ids").toString())
                        writes += method to 65L
                        if (!ignoreLifecycle) order.remove('A')
                        if (lostAcknowledgement) throw IOException("Reply lost")
                        reply(tag, JSONObject())
                    }
                    method == "torrent-start" || method == "torrent-stop" -> {
                        assertEquals(1, args.length())
                        val ids = args.getJSONArray("ids")
                        assertEquals(1, ids.length())
                        assertEquals(65L, ids.getLong(0))
                        writes += method to ids.getLong(0)
                        if (!ignoreLifecycle) started = method == "torrent-start"
                        if (lostAcknowledgement) throw IOException("Reply lost")
                        reply(tag, JSONObject())
                    }
                    else -> {
                        val ids = args.getJSONArray("ids")
                        assertEquals(1, ids.length())
                        val selected = ids.getLong(0)
                        writes += method to selected
                        val letter = selected.toInt().toChar()
                        val position = order.indexOf(letter)
                        order.removeAt(position)
                        order.add(if (method == "queue-move-up") position - 1 else 0, letter)
                        if (lostAcknowledgement) throw IOException("Fixture response lost")
                        reply(tag, JSONObject())
                    }
                }
            })

        fun row(letter: Char, position: Int) = JSONObject().apply {
            put("queuePosition", when {
                splitSeed == null -> position
                letter == splitSeed -> 1
                else -> order.filterNot { it == splitSeed }.indexOf(letter) + 1
            })
            put("hashString", letter.toString().repeat(40))
            put("id", letter.code)
            put("name", if (letter == 'A') titleA else "Synthetic $letter")
            put("metadataPercentComplete", if (firstActive && letter == 'A') 0.0 else 1.0)
            put("status", if (firstActive && letter == 'A') 4 else 0)
            put("downloadDir", folders[letter] ?: "/fixture/payload")
            put("wanted", JSONArray(if (letter == 'A') listOf(true, true) else listOf(true)))
            put("torrentFile", "/fixture/private/$letter.torrent")
            put("addedDate", registrationTime)
            put("magnetLink", "magnet:?xt=urn:btih:" + letter.lowercase().repeat(40) + "&dn=Fixture")
            put("isPrivate", false)
            if (idleRates) put("rateDownload", 0).put("rateUpload", 0)
            put("error", 0)
            put("isForced", false)
            put("speedLimitDownload", downCap)
            put("speedLimitUpload", upCap)
            put("sequential", if (letter == 'A') sequential else false)
            put("status.biglybt", 70)
            val selected = if (letter == 'A') 50L * wanted.count { it } else 100L
            put("totalSize", 100)
            put("sizeWhenDone", selected)
            put("leftUntilDone", if (seeds || letter == splitSeed) 0L else selected)
            put("downloadedEver", 0)
            put("uploadedEver", 0)
            accepted[letter]?.let { put("hashString", it.infoHash).put("name", it.preview.name)
                .put("magnetLink", "magnet:?xt=urn:btih:" + it.infoHash + "&dn=Fixture") }
        }

        private fun reply(tag: Int, result: JSONObject) = TransmissionReadOnlyRpc.Response(200, emptyMap(),
            JSONObject().put("tag", tag).put("result", "success").put("arguments", result).toString())
    }
}
