package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class QBittorrentQueueOrderTest {
    private val a = "a".repeat(40)
    private val b = "b".repeat(40)
    private val c = "c".repeat(40)

    private fun row(hash: String, position: Int, state: String = "stoppedDL") =
        """{"hash":"$hash","infohash_v1":"$hash","infohash_v2":"","priority":$position,"added_on":1711111111,"state":"$state","save_path":"/fixture","download_path":"","completed":0,"total_size":16384,"force_start":false,"name":"item-$hash"}"""

    private fun before() = "[${row(a, 1)},${row(b, 2)},${row(c, 3)}]"
    private fun front() = "[${row(a, 2)},${row(b, 3)},${row(c, 1)}]"

    private class Wire(
        vararg inventories: String,
        private val actionStatus: Int? = 204,
        var version: String = "v5.3.1",
        private val queueEnabled: Boolean = true
    ) : QBittorrentReadOnlyRpc.Wire {
        private val remaining = inventories.iterator()
        var extra = ""
        val calls = mutableListOf<String>()
        val writes = mutableListOf<String>()

        override suspend fun exchange(request: QBittorrentReadOnlyRpc.Request): QBittorrentReadOnlyRpc.Response {
            val path = request.url.path.substringAfter("/api/v2/")
            calls += path
            if (path == "auth/login") return QBittorrentReadOnlyRpc.Response(204, "",
                mapOf("Set-Cookie" to listOf("QBT_SID_8080=disposable-queue-session")))
            assertNotNull(request.cookie)
            return when (path) {
                "app/version" -> QBittorrentReadOnlyRpc.Response(200, version)
                "app/preferences" -> QBittorrentReadOnlyRpc.Response(200, """{"queueing_enabled":$queueEnabled,"max_active_downloads":2,"max_active_uploads":3,"max_active_torrents":5,"dont_count_slow_torrents":false$extra}""")
                "torrents/info" -> {
                    assertEquals("limit=513", request.url.query)
                    QBittorrentReadOnlyRpc.Response(200, remaining.next())
                }
                "torrents/pause", "torrents/resume", "app/setPreferences", "torrents/start", "torrents/stop", "torrents/setForceStart", "torrents/delete",
                "torrents/topPrio", "torrents/bottomPrio", "torrents/increasePrio", "torrents/decreasePrio" -> {
                    assertEquals("POST", request.method)
                    writes += requireNotNull(request.body).toString(Charsets.UTF_8)
                    QBittorrentReadOnlyRpc.Response(actionStatus ?: throw IOException("lost reply"), "")
                }
                else -> error("Unexpected RPC path $path")
            }
        }
    }

    private fun client(wire: Wire) =
        QBittorrentClient(RemoteCredentials("https://example.invalid/", "fixture", "disposable"), wire)

    @Test fun slowThresholdsUseExactSingleKeyAndRefuseDriftOrInvalidUnits(): Unit = runBlocking {
        val wire = Wire()
        val client = client(wire)
        val fields = listOf(QueueField.SLOW_DOWNLOAD, QueueField.SLOW_UPLOAD, QueueField.SLOW_SECONDS)
        val blank = requireNotNull(client.nativeQueue())
        fun settings(value: String) = ""","slow_torrent_dl_rate_threshold":2,"slow_torrent_ul_rate_threshold":3,"slow_torrent_inactive_timer":$value"""
        wire.extra = settings("60")
        val before = requireNotNull(client.nativeQueue())
        for (field in fields) {
            val target = QueueTarget.Threshold(23)
            assertNotNull(ClientQueueEditor.representable(blank, field, target))
            assertNotNull(ClientQueueEditor.representable(before, field, QueueTarget.Slots(23)))
            assertNotNull(ClientQueueEditor.representable(before, field, QueueTarget.Threshold(field.thresholdRange.last + 1)))
            assertNull(ClientQueueEditor.representable(before, field, QueueTarget.Threshold(0)))
            client.setNativeQueue(before, field, target)
            assertEquals("""json={"${field.thresholdKey}":23}""", java.net.URLDecoder.decode(wire.writes.last(), "UTF-8"))
            val after = before.copy(thresholds = before.thresholds + (field to 23L))
            assertTrue(ClientQueueEditor.satisfies(after, field, target))
            assertTrue(ClientQueueEditor.unchangedExcept(before, after, field))
            assertFalse(ClientQueueEditor.unchangedExcept(before, after.copy(exemptSlow = true), field))
        }
        wire.extra = settings("61")
        val editor = ClientQueueEditor(client, 1, 0)
        assertTrue(editor.apply(before, QueueField.SLOW_DOWNLOAD, QueueTarget.Threshold(23))
            is SettingEditOutcome.ChangedSinceReview)
        wire.extra = settings("\"60\"")
        assertNull(client.nativeQueue())
        assertEquals(3, wire.writes.size)
    }

    @Test fun limitImpactRequiresStableCompleteReadsAndKeepsForcedJobsDistinct(): Unit = runBlocking {
        fun job(hash: String, state: String) = row(hash, 1, state)
            .replace("item-$hash", "Private fixture").replace("false", (state == "forcedUP").toString())
        val seed = job(a, "forcedUP")
        val download = job(b, "stalledDL")
        val first = "[$seed,$download]"
        val wire = Wire(first, "[$download,$seed]", first, first.replace("stalledDL", "queuedDL"),
            "[$seed,$seed]", first.replace("1711111111", "null"))
        val client = client(wire)
        val activity = requireNotNull(client.queueLimitActivity())
        val limit = NativeQueue.Limit(true, 3)
        val lines = requireNotNull(activity.preview(QueueField.SEEDS, QueueTarget.Slots(1),
            NativeQueue(true, limit, limit, limit)))
        assertTrue("Downloading · 1" in lines)
        assertTrue("Seeding (forced) · Private fixture" in lines)
        assertTrue("Forced across these groups · 1" in lines)
        assertFalse(activity.toString().contains("Private"))
        repeat(3) { assertNull(client.queueLimitActivity()) }
        assertTrue(wire.writes.isEmpty())
    }

    @Test fun legacyMovesKeepTheirVersionAndRefuseContradictoryStates(): Unit = runBlocking {
        val initial = before().replace("stoppedDL", "pausedDL")
        val moved = front().replace("stoppedDL", "pausedDL")
        val wire = Wire(initial, initial, moved, moved, initial, version = "v4.6.3", actionStatus = 200)
        val client = client(wire)
        withContext(ClientOperationWriteBoundary {}) {
            assertTrue(client.moveInStoppedQueue(c, client.queueRoster(), QueueOrderMove.FRONT)
                is ClientOperationOutcome.Verified)
            val review = client.queueRoster()
            wire.version = "v5.1.0"
            assertTrue(client.moveInStoppedQueue(c, review, QueueOrderMove.BACK) is ClientOperationOutcome.Refused)
        }
        assertEquals(listOf("hashes=$c"), wire.writes)
        for (bad in listOf(before(), initial.replaceFirst("false", "true"),
            initial.replaceFirst("pausedDL", "pausedUP"))) {
            val blocked = Wire(bad, version = "v4.6.3")
            assertTrue(runCatching { client(blocked).queueRoster() }.isFailure)
            assertTrue(blocked.writes.isEmpty())
        }
    }

    @Test fun version510SupportsStoppedMovesAndCannotReuseAnotherVersionReview(): Unit = runBlocking {
        val middle = "[${row(a, 1)},${row(b, 3)},${row(c, 2)}]"
        val wire = Wire(before(), before(), middle, middle, before(), before(), front(), front(), before(),
            before(), before(), actionStatus = 200, version = "v5.1.0")
        val client = client(wire)
        var review = client.queueRoster()
        withContext(ClientOperationWriteBoundary { }) {
            for (move in listOf(QueueOrderMove.EARLIER, QueueOrderMove.LATER, QueueOrderMove.FRONT, QueueOrderMove.BACK)) {
                assertTrue(client.moveInStoppedQueue(c, review, move) is ClientOperationOutcome.Verified)
                review = requireNotNull(review.move(c, move))
            }
            assertNull(client.reviewAdmission(c))
            wire.version = "v5.3.1"
            assertTrue(client.moveInStoppedQueue(c, review, QueueOrderMove.FRONT) is ClientOperationOutcome.Refused)
        }
        assertEquals(List(4) { "hashes=$c" }, wire.writes)
    }

    @Test fun observesAcknowledgedChangeBeforeConfirmingOneExactMove(): Unit = runBlocking {
        val wire = Wire(before(), before(), before(), front(), front(), front(), before())
        val client = client(wire)
        var attempts = 0
        val boundary = ClientOperationWriteBoundary {
            assertEquals(attempts, wire.writes.size)
            attempts++
        }
        val reviewed = client.queueRoster()
        assertTrue(withContext(boundary) { client.moveInStoppedQueue(c, reviewed, QueueOrderMove.FRONT) }
            is ClientOperationOutcome.Verified)
        val atFront = client.queueRoster()
        assertEquals(1, atFront.position(c))
        assertTrue(withContext(boundary) { client.moveInStoppedQueue(c, atFront, QueueOrderMove.BACK) }
            is ClientOperationOutcome.Verified)
        assertEquals(listOf("hashes=$c", "hashes=$c"), wire.writes)
        assertEquals(listOf("torrents/topPrio", "torrents/bottomPrio"),
            wire.calls.filter { it.endsWith("Prio") })
    }

    @Test fun adjacentMovesVerifyTheExactStoppedRosterAndRefuseTheTerminalPosition() = runBlocking {
        val earlier = "[${row(a, 1)},${row(b, 3)},${row(c, 2)}]"
        val wire = Wire(before(), before(), earlier, earlier, before())
        val client = client(wire)
        val review = client.queueRoster()
        withContext(ClientOperationWriteBoundary { }) {
            assertTrue(client.moveInStoppedQueue(c, review, QueueOrderMove.EARLIER) is ClientOperationOutcome.Verified)
            val reviewedEarlier = requireNotNull(review.move(c, QueueOrderMove.EARLIER))
            assertEquals(2, reviewedEarlier.position(c))
            assertTrue(client.moveInStoppedQueue(c, reviewedEarlier, QueueOrderMove.LATER) is ClientOperationOutcome.Verified)
            assertTrue(client.moveInStoppedQueue(c, review, QueueOrderMove.LATER) is ClientOperationOutcome.Refused)
        }
        assertEquals(listOf("hashes=$c", "hashes=$c"), wire.writes)
        assertEquals(listOf("torrents/increasePrio", "torrents/decreasePrio"), wire.calls.filter { it.endsWith("Prio") })
    }

    @Test fun rejectsUnknownIdentityNoncontiguousOrCoercedPositionsAndUnsupportedSessions(): Unit = runBlocking {
        val malformed = listOf(
            before().replaceFirst("\"infohash_v2\":\"\"", "\"infohash_v2\":\"${"f".repeat(64)}\""),
            before().replaceFirst("\"infohash_v2\":\"\",", ""),
            before().replaceFirst("\"priority\":1", "\"priority\":2"),
            before().replaceFirst("\"priority\":1", "\"priority\":1.0"),
            before().replaceFirst("\"priority\":1", "\"priority\":1,\"priority\":1")
        )
        val wires = malformed.map { Wire(it) } + listOf(Wire(version = "v5.3.0"), Wire(queueEnabled = false))
        wires.forEach {
            try {
                client(it).queueRoster()
                fail("An ambiguous or unsupported queue cannot be reviewed")
            } catch (_: IOException) { }
            assertTrue(it.writes.isEmpty())
        }
    }

    @Test fun refusesStalePlaceActiveBystanderAndAReviewFromAnotherClient(): Unit = runBlocking {
        val wire = Wire(before(), before().replaceFirst("/fixture", "/replaced"))
        val original = client(wire)
        val reviewed = original.queueRoster()
        val boundary = ClientOperationWriteBoundary { fail("No move is authorized") }
        assertTrue(withContext(boundary) { original.moveInStoppedQueue(c, reviewed, QueueOrderMove.FRONT) }
            is ClientOperationOutcome.Refused)
        val otherWire = Wire(before(), before().replaceFirst("stoppedDL", "downloading"))
        val other = client(otherWire)
        assertTrue(withContext(boundary) { other.moveInStoppedQueue(c, reviewed, QueueOrderMove.FRONT) }
            is ClientOperationOutcome.Refused)
        val active = other.queueRoster()
        assertFalse(active.allStopped)
        assertTrue(wire.writes.isEmpty())
        assertTrue(otherWire.writes.isEmpty())
    }

    @Test fun lostReplyAndSessionRefusalNeverRepeatARequest(): Unit = runBlocking {
        listOf(null, 403).forEach { status ->
            val wire = Wire(before(), before(), actionStatus = status)
            val client = client(wire)
            val reviewed = client.queueRoster()
            assertTrue(withContext(ClientOperationWriteBoundary {}) {
                client.moveInStoppedQueue(c, reviewed, QueueOrderMove.FRONT)
            } is ClientOperationOutcome.Uncertain)
            assertEquals(1, wire.calls.count { it == "auth/login" })
            assertEquals(listOf("hashes=$c"), wire.writes)
        }
    }
    private fun seed(hash: String, state: String = "stalledUP") = org.json.JSONObject(row(hash, 0, state))
        .put("completed", 16384).put("amount_left", 0).put("progress", 1)

    @Test fun stoppedSeedsRemainInPreflightAndReadbackButOutsideDownloadOrder(): Unit = runBlocking {
        val d = "d".repeat(40)
        fun mixed(seedB: Any = seed(b, "stoppedUP"), moved: Boolean = false) =
            "[${row(a, if (moved) 2 else 1)},$seedB,${row(c, if (moved) 1 else 2)},${seed(d, "stoppedUP")}]"
        for (legacy in listOf(false, true)) {
            fun native(rows: String) = if (legacy) rows.replace("stopped", "paused") else rows
            val version = if (legacy) "v4.6.3" else "v5.3.1"
            val changed = mixed(seed(b, "stoppedUP").put("added_on", 1711111112))
            val wire = Wire(native(mixed()), native(changed), native(mixed()), native(mixed(moved = true)), version = version)
            val client = client(wire)
            val review = client.queueRoster()
            assertEquals(2, review.size)
            assertEquals(2, review.excludedSeeds)
            assertTrue(review.outsideDownloadOrder(b))
            assertNull(review.move(d, QueueOrderMove.FRONT))
            withContext(ClientOperationWriteBoundary {}) {
                assertTrue(client.moveInStoppedQueue(c, review, QueueOrderMove.FRONT) is ClientOperationOutcome.Refused)
                assertTrue(client.moveInStoppedQueue(c, review, QueueOrderMove.FRONT) is ClientOperationOutcome.Verified)
            }
            assertEquals(listOf("hashes=$c"), wire.writes)
            for (invalid in listOf(seed(a, "stoppedUP"), seed(b, "stoppedUP").put("amount_left", 1),
                seed(b, "stoppedUP").put("progress", 0.9), seed(b, "stoppedUP").put("infohash_v2", "f".repeat(64)))) {
                try {
                    this@QBittorrentQueueOrderTest.client(Wire(native(mixed(invalid)), version = version)).queueRoster()
                    fail("An ambiguous seed cannot be excluded")
                } catch (_: IOException) { }
            }
        }
    }

    @Test fun v2AndHybridJobsKeepTheirWholeIdentityAndCanMove(): Unit = runBlocking {
        val v2 = "e".repeat(40) + "0".repeat(24)
        val hybrid = "f".repeat(40) + "1".repeat(24)
        fun typed(topic: String, position: Int, v1: String = "", added: Int = 1711111111) = org.json.JSONObject(row(topic.take(40), position))
            .put("infohash_v1", v1).put("infohash_v2", topic).put("added_on", added).toString()
        fun queue(first: Int, second: Int, third: Int, v1: String = b, added: Int = 1711111111) =
            "[${row(a, first)},${typed(v2, second)},${typed(hybrid, third, v1, added)}]"
        for (version in listOf("v4.6.3", "v5.3.1")) {
            fun native(rows: String) = if (version == "v4.6.3") rows.replace("stopped", "paused") else rows
            // A v1 job moves past them, then the hybrid job moves itself.
            val wire = Wire(native(queue(1, 2, 3)), native(queue(1, 2, 3)), native(queue(3, 1, 2)),
                native(queue(3, 1, 2)), native(queue(3, 1, 2)), native(queue(3, 2, 1)), version = version)
            val client = client(wire)
            val review = client.queueRoster()
            val registration = requireNotNull(QBittorrentReportedIdentity.read(
                org.json.JSONObject(typed(hybrid, 3, b)), hybrid.take(40)))
            assertNull("a shortened locator cannot name the job", review.move(hybrid.take(40), QueueOrderMove.FRONT))
            assertNotNull(review.targetProblem(hybrid.take(40), ""))
            assertNull(review.targetProblem(hybrid.take(40), registration.queueOwner.token, registration.queueOwner))
            withContext(ClientOperationWriteBoundary {}) {
                assertTrue(client.moveInStoppedQueue(a, review, QueueOrderMove.BACK) is ClientOperationOutcome.Verified)
                val moved = client.moveReportedInQueue(registration, client.queueRoster(), QueueOrderMove.FRONT)
                assertTrue(moved is ClientOperationOutcome.Verified)
                assertEquals(registration.receiptHash, moved.hash)
                // A different registration of the same job was never reviewed.
                val replaced = registration.copy(addedSeconds = 1711111112)
                assertTrue(client.moveReportedInQueue(replaced, review, QueueOrderMove.FRONT) is ClientOperationOutcome.Refused)
            }
            assertEquals(listOf("hashes=$a", "hashes=${hybrid.take(40)}"), wire.writes)
            try {
                client(Wire(native(queue(1, 2, 3, v1 = a)), version = version)).queueRoster()
                fail("Two jobs with one v1 topic cannot be told apart")
            } catch (_: IOException) { }
        }
    }

    @Test fun runningJobsAndSeedsKeepTheirRegistrationsThroughAMove(): Unit = runBlocking {
        val d = "d".repeat(40)
        fun live(done: Int, moved: Boolean = false, held: String = "stopped", added: Int = 1711111111) =
            "[${org.json.JSONObject(row(a, if (moved) 2 else 1, "downloading")).put("completed", done)}," +
                "${row(b, if (moved) 3 else 2, held + "DL")},${row(c, if (moved) 1 else 3, "queuedDL")}," +
                "${seed(d, if (moved) "queuedUP" else "uploading").put("added_on", added)}]"
        for (version in QBittorrentClient.queueOrderVersions) {
            fun native(rows: String) = if (version == "v4.6.3") rows.replace("stopped", "paused") else rows
            val wire = Wire(native(live(1)), native(live(4096)), native(live(8192, moved = true)),
                native(live(8192, moved = true)), version = version, actionStatus = 200)
            val client = client(wire)
            val review = client.queueRoster()
            assertEquals(3, review.size)
            assertEquals(3, review.notStopped)
            assertEquals(1, review.excludedSeeds)
            withContext(ClientOperationWriteBoundary {}) {
                assertTrue(client.moveInStoppedQueue(c, review, QueueOrderMove.FRONT) is ClientOperationOutcome.Verified)
            }
            assertEquals(listOf("hashes=$c"), wire.writes)
            for (changed in listOf(live(1, held = "queued"), live(1, added = 1711111112))) {
                val stale = Wire(native(live(1)), native(changed), version = version)
                val other = client(stale)
                val reviewed = other.queueRoster()
                withContext(ClientOperationWriteBoundary { fail("No move is authorized") }) {
                    assertTrue(other.moveInStoppedQueue(c, reviewed, QueueOrderMove.FRONT) is ClientOperationOutcome.Refused)
                }
                assertTrue(stale.writes.isEmpty())
            }
        }
    }

    @Test fun completedJobsShareZeroWithoutTakingDownloadPositions() {
        val owner = Any()
        val session = Any()
        val cap = NativeQueue.Limit(true, 1)
        fun read(target: String, rows: String, total: Long = 2) = RemoteAdmission.read(owner, session, target,
            NativeQueue(true, cap, cap, NativeQueue.Limit(true, total)), true, org.json.JSONArray(rows))
        val mode = RemoteAdmission.Mode.MAKE_ROOM
        val download = read(c, "[${row(a, 1, "downloading")},${seed(b)},${row(c, 2)}]")
        val shuffled = read(c, "[${row(c, 2)},${seed(b)},${row(a, 1, "downloading")}]")
        assertTrue(download.matches(shuffled, emptySet()))
        assertTrue(download.ready)
        assertFalse(download.canWait)
        assertFalse(download.canForce)
        assertFalse(download.permits(mode, setOf(b)))
        assertTrue(download.permits(mode, setOf(a)))
        assertTrue(download.permits(mode, setOf(a, b), setOf(b)))

        val restricted = RemoteAdmission.read(owner, session, c, NativeQueue(true, cap, cap, NativeQueue.Limit(true, 2)),
            true, org.json.JSONArray("[${seed(c, "stoppedUP")},${row(a, 1, "downloading")},${seed(b)}]"), "v5.1.0")
        assertTrue(restricted.permits(mode, setOf(b)))
        assertFalse(restricted.permits(mode, setOf(a)))
        assertFalse(restricted.permits(mode, setOf(b), setOf(b)))
        assertFalse(restricted.canWait || restricted.canForce)
        val seedTarget = read(c, "[${seed(c, "stoppedUP")},${row(a, 1, "downloading")},${seed(b)}]")
        assertFalse(seedTarget.permits(mode, setOf(a)))
        assertTrue(seedTarget.permits(mode, setOf(b)))
        val after = read(c, "[${row(a, 1, "downloading")},${seed(c)}]")
        assertTrue(seedTarget.matches(after, setOf(b), mode, setOf(b)))
        assertFalse(seedTarget.removalGap(org.json.JSONArray("[${row(a, 1, "downloading")},${seed(c, "stoppedUP")}]"), b))
        val changed = read(c, "[${row(a, 1, "downloading")},${row(c, 2, "downloading")}]")
        assertFalse(seedTarget.matches(changed, setOf(b), mode, setOf(b)))
    }

    @Test fun mixedAdmissionRejectsConflictingSeedFactsAndDuplicateLocators() {
        val cap = NativeQueue.Limit(true, 1)
        for (bad in listOf(seed(b).put("amount_left", 42), seed(b).put("completed", 0),
            seed(b).put("progress", 0.7), seed(b).put("priority", 2), seed(b).put("infohash_v2", "b".repeat(64)), seed(a))) {
            assertTrue(runCatching {
                RemoteAdmission.read(Any(), Any(), a, NativeQueue(true, cap, cap, cap), true,
                    org.json.JSONArray("[${row(a, 1)},$bad]"))
            }.isFailure)
        }
        assertTrue(runCatching {
            RemoteAdmission.read(Any(), Any(), a, NativeQueue(true, cap, cap, cap), true,
                org.json.JSONArray("[${row(a, 1)},${seed(b)},${row(c, 3)}]"))
        }.isFailure)
    }

    private fun full(first: String = "stalledDL", second: String = "downloading", last: String = "stoppedDL") =
        "[${row(a, 1, first)},${row(b, 2, second)},${row(c, 3, last)}]"

    @Test fun legacyAdmissionStopsOnlyAndResumesWithTheReviewedProtocol(): Unit = runBlocking {
        val initial = full(last = "pausedDL")
        val paused = full(first = "pausedDL", last = "pausedDL")
        val final = full(first = "pausedDL", last = "stalledDL")
        val wire = Wire(initial, initial, initial, paused, paused, paused, final, final, version = "v4.6.3")
        val client = client(wire)
        val plan = requireNotNull(client.reviewAdmission(c))
        val mode = RemoteAdmission.Mode.MAKE_ROOM
        assertTrue(plan.canWait && plan.canForce && plan.stopOnly)
        withContext(ClientOperationWriteBoundary {}) {
            assertTrue(client.applyAdmissionStep(plan, mode, setOf(a), emptySet(), setOf(a))
                is ClientOperationOutcome.Refused)
            assertTrue(wire.writes.isEmpty())
            assertTrue(client.applyAdmissionStep(plan, mode, setOf(a), emptySet()) is ClientOperationOutcome.Verified)
            assertTrue(client.applyAdmissionStep(plan, mode, setOf(a), setOf(a)) is ClientOperationOutcome.Verified)
        }
        assertEquals(listOf("torrents/pause", "torrents/resume"), wire.calls.filter { it.endsWith("pause") || it.endsWith("resume") })
        assertEquals(listOf("hashes=$a", "hashes=$c"), wire.writes)
        for ((version, rows) in listOf("v4.6.3" to full(), "v5.3.1" to initial)) {
            val wrong = Wire(rows, version = version)
            assertTrue(runCatching { client(wrong).reviewAdmission(c) }.isFailure)
            assertTrue(wrong.writes.isEmpty())
        }
    }

    @Test fun legacySeedForceRequiresTheSameVersionAndNeverAllowsRemoval(): Unit = runBlocking {
        // The fixture has three upload slots. Fill all three before reviewing a fourth seed.
        val active = "${seed(a)},${seed("d".repeat(40))},${seed("e".repeat(40))},${row(b, 1, "downloading")}"
        val initial = "[$active,${seed(c, "pausedUP")}]"
        val forced = "[$active,${seed(c, "forcedUP").put("force_start", true)}]"
        val wire = Wire(initial, initial, initial, initial, forced, forced, version = "v4.6.3")
        val client = client(wire)
        val plan = requireNotNull(client.reviewAdmission(c))
        assertTrue(plan.canForce && plan.stopOnly && !plan.canWait)
        withContext(ClientOperationWriteBoundary {}) {
            wire.version = "v5.3.1"
            assertTrue(client.applyAdmissionStep(plan, RemoteAdmission.Mode.FORCE, emptySet(), emptySet())
                is ClientOperationOutcome.Refused)
            assertTrue(wire.writes.isEmpty())
            wire.version = "v4.6.3"
            assertTrue(client.applyAdmissionStep(plan, RemoteAdmission.Mode.FORCE, emptySet(), emptySet())
                is ClientOperationOutcome.Verified)
        }
        assertEquals(listOf("hashes=$c&value=true"), wire.writes)
    }

    @Test fun version510WaitsButCannotRemoveOrCrossVersions(): Unit = runBlocking {
        val queued = full(last = "queuedDL")
        val wire = Wire(full(), full(), full(), full(), queued, queued, version = "v5.1.0")
        val client = client(wire)
        val plan = requireNotNull(client.reviewAdmission(c))
        assertTrue(plan.canWait && plan.canForce && plan.stopOnly)
        assertTrue(plan.permits(RemoteAdmission.Mode.MAKE_ROOM, setOf(a)))
        withContext(ClientOperationWriteBoundary { }) {
            assertTrue(client.applyAdmissionStep(plan, RemoteAdmission.Mode.MAKE_ROOM, setOf(a), emptySet(), setOf(a))
                is ClientOperationOutcome.Refused)
            wire.version = "v5.3.1"
            assertTrue(client.applyAdmissionStep(plan, RemoteAdmission.Mode.WAIT, emptySet(), emptySet())
                is ClientOperationOutcome.Refused)
            assertTrue(wire.writes.isEmpty())
            wire.version = "v5.1.0"
            assertTrue(client.applyAdmissionStep(plan, RemoteAdmission.Mode.WAIT, emptySet(), emptySet())
                is ClientOperationOutcome.Verified)
        }
        assertEquals(listOf("hashes=$c"), wire.writes)
    }

    @Test fun removeThenStopCompactsOnlyTheApprovedPrefixAndKeepsData() = runBlocking {
        val one = "[${row(b, 1, "downloading")},${row(c, 2)}]"
        val two = "[${row(b, 1)},${row(c, 2)}]"
        val final = "[${row(b, 1)},${row(c, 2, "downloading")}]"
        val gap = "[${row(b, 2, "downloading")},${row(c, 3)}]"
        val wire = Wire(full(), full(), full(), gap, one, one, one, two, two, two, final, final)
        val client = client(wire)
        val plan = requireNotNull(client.reviewAdmission(c))
        val mode = RemoteAdmission.Mode.MAKE_ROOM
        val both = setOf(b, a)
        var dispatched = 0
        withContext(ClientOperationWriteBoundary { dispatched++ }) {
            assertTrue(client.applyAdmissionStep(plan, mode, both, emptySet(), setOf(c)) is ClientOperationOutcome.Refused)
            for ((done, expected) in listOf(emptySet<String>() to a, setOf(a) to b, both to c)) {
                val step = client.applyAdmissionStep(plan, mode, both, done, setOf(a))
                assertTrue(step is ClientOperationOutcome.Verified && step.hash == expected)
            }
        }
        assertEquals(3, dispatched)
        assertEquals(listOf("hashes=$a&deleteFiles=false", "hashes=$b", "hashes=$c"), wire.writes)
    }

    @Test fun removalRefusesAChangedSurvivorAndNeverRepeatsALostReply() = runBlocking {
        val changed = "[${row(b, 1, "downloading").replace("/fixture", "/other")},${row(c, 2)}]"
        val mode = RemoteAdmission.Mode.MAKE_ROOM
        val held = setOf(a)
        for (status in listOf(204, null, 403)) {
            val wire = Wire(full(), full(), full(), *Array(9) { changed }, actionStatus = status)
            val client = client(wire)
            val plan = requireNotNull(client.reviewAdmission(c))
            withContext(ClientOperationWriteBoundary { }) {
                val result = client.applyAdmissionStep(plan, mode, held, emptySet(), held)
                if (status == 204) assertTrue(result is ClientOperationOutcome.Pending)
                else assertTrue(result is ClientOperationOutcome.Uncertain)
            }
            assertEquals(listOf("hashes=$a&deleteFiles=false"), wire.writes)
            assertEquals(1, wire.calls.count { it == "auth/login" })
        }
    }

    @Test fun stoppingAllRequiresEveryConfirmedPrefixBeforeAdmission() = runBlocking {
        val one = full("stoppedDL")
        val two = before()
        val final = full("stoppedDL", "stoppedDL", "downloading")
        val wire = Wire(full(), full(), full(), one, one, one, two, two, two, final, final)
        val client = client(wire)
        val plan = requireNotNull(client.reviewAdmission(c))
        val mode = RemoteAdmission.Mode.MAKE_ROOM
        assertFalse(plan.permits(mode, emptySet()))
        assertFalse(plan.permits(mode, setOf(c)))
        assertTrue(plan.permits(mode, setOf(b)))
        val both = setOf(b, a)
        var dispatched = 0
        withContext(ClientOperationWriteBoundary { dispatched++ }) {
            assertTrue(client.applyAdmissionStep(plan, mode, both, setOf(b)) is ClientOperationOutcome.Refused)
            for ((done, expected) in listOf(emptySet<String>() to a, setOf(a) to b, both to c)) {
                val step = client.applyAdmissionStep(plan, mode, both, done)
                assertTrue(step is ClientOperationOutcome.Verified && step.hash == expected)
            }
        }
        assertEquals(3, dispatched)
        assertEquals(listOf("hashes=$a", "hashes=$b", "hashes=$c"), wire.writes)
    }

    @Test fun refusePreemptionOrAnyStaleRegistrationBeforeDispatch() = runBlocking {
        val higher = full("stoppedDL", "downloading", "stalledDL")
        val plan = requireNotNull(client(Wire(higher, higher)).reviewAdmission(a))
        assertFalse(plan.canWait)
        assertTrue(plan.permits(RemoteAdmission.Mode.FORCE, emptySet()))
        for (changed in listOf(full().replace("item-$b", "renamed"), full().replace("/fixture", "/new"),
            full().replace("1711111111", "1711111112"), full().replace("16384", "42"), full("queuedDL"))) {
            val wire = Wire(full(), full(), changed)
            val client = client(wire)
            val current = requireNotNull(client.reviewAdmission(c))
            assertTrue(current.canWait)
            withContext(ClientOperationWriteBoundary { fail("Stale write") }) {
                assertTrue(client.applyAdmissionStep(current, RemoteAdmission.Mode.WAIT, emptySet(), emptySet())
                    is ClientOperationOutcome.Refused)
            }
            assertTrue(wire.writes.isEmpty())
        }
    }

    @Test fun queuedMixedDownloadNeedsFullDownloadSlotsAndLowerRank() = runBlocking {
        val d = "d".repeat(40)
        val before = "[${seed(d)},${row(a, 1, "downloading")},${row(b, 2, "stalledDL")},${row(c, 3)}]"
        val after = before.replace(row(c, 3), row(c, 3, "queuedDL"))
        for (version in listOf("v5.1.0", "v5.3.1")) {
            val wire = Wire(before, before, before, after, after, version = version)
            val client = client(wire)
            val review = requireNotNull(client.reviewAdmission(c))
            assertTrue(review.canWait)
            val outcome = withContext(ClientOperationWriteBoundary { }) {
                client.applyAdmissionStep(review, RemoteAdmission.Mode.WAIT, emptySet(), emptySet())
            }
            assertTrue(outcome is ClientOperationOutcome.Verified)
            assertEquals(listOf("hashes=$c"), wire.writes)
            fun plan(downloads: Long, rows: String) = RemoteAdmission.read(client, Any(), c,
                NativeQueue(true, NativeQueue.Limit(true, downloads), NativeQueue.Limit(true, 1),
                    NativeQueue.Limit(true, 3)), true, org.json.JSONArray(rows), version)
            assertTrue(plan(2, before).canWait)
            assertFalse(plan(2, before.replace(row(c, 3), row(c, 2))
                .replace(row(b, 2, "stalledDL"), row(b, 3, "stalledDL"))).canWait)
            assertFalse(plan(3, before).canWait)
            assertTrue(plan(3, before).canForce)
        }
    }

    @Test fun v2AndHybridJobsTakePartInAFullQueueUnderTheirCompleteRegistration() = runBlocking {
        val v2 = "e".repeat(64)
        val hybrid = "d".repeat(64)
        fun bep52(digest: String, v1: String, position: Int, state: String, added: Long = 1711111111) =
            org.json.JSONObject(row(digest.take(40), position, state)).put("infohash_v1", v1).put("infohash_v2", digest).put("added_on", added)
        fun queue(victim: String, target: String, added: Long = 1711111111) =
            "[${row(a, 1, "downloading")},${bep52(hybrid, b, 2, victim, added)},${bep52(v2, "", 3, target)}]"
        val before = queue("downloading", "stoppedDL")
        val held = queue("stoppedDL", "stoppedDL")
        val after = queue("stoppedDL", "downloading")
        val wire = Wire(before, before, before, held, held, held, after, after)
        val client = client(wire)
        val review = requireNotNull(client.reviewAdmission(v2.take(40)))
        assertEquals(v2, review.target.receiptHash)
        val victim = review.active.single { it.hash == hybrid.take(40) }
        assertEquals(io.github.gamesbyian.chunks.model.TorrentIdentity(b, hybrid).encode(), victim.receiptHash)
        assertEquals(hybrid, victim.shownHash)
        val holds = setOf(victim.hash)
        withContext(ClientOperationWriteBoundary { }) {
            assertTrue(client.applyAdmissionStep(review, RemoteAdmission.Mode.MAKE_ROOM, holds, emptySet()) is ClientOperationOutcome.Verified)
            assertTrue(client.applyAdmissionStep(review, RemoteAdmission.Mode.MAKE_ROOM, holds, holds) is ClientOperationOutcome.Verified)
        }
        assertEquals(listOf("hashes=${hybrid.take(40)}", "hashes=${v2.take(40)}"), wire.writes)
        // The same locator under another registration was never reviewed.
        val stale = Wire(before, before, queue("downloading", "stoppedDL", added = 1711111112))
        val other = client(stale)
        val old = requireNotNull(other.reviewAdmission(v2.take(40)))
        withContext(ClientOperationWriteBoundary { fail("Nothing may be sent") }) {
            assertTrue(other.applyAdmissionStep(old, RemoteAdmission.Mode.MAKE_ROOM, holds, emptySet()) is ClientOperationOutcome.Refused)
        }
        assertTrue(stale.writes.isEmpty())
    }

    @Test fun forcedSeedAndMixedDownloadNeedExactBystanders() = runBlocking {
        for (version in listOf("v5.1.0", "v5.3.1")) for (upload in listOf(false, true)) {
            val d = "d".repeat(40)
            val e = "e".repeat(40)
            fun inventory(forced: Boolean = false, changed: Boolean = false): String {
                val sibling = seed(b).apply { if (changed) put("added_on", 1711111122) }
                val target = if (upload) seed(c, if (forced) "forcedUP" else "stoppedUP")
                    else org.json.JSONObject(row(c, 3, if (forced) "forcedDL" else "stoppedDL"))
                target.put("force_start", forced)
                val others = if (upload) "${seed(d)},${seed(e)}" else row(d, 2, "downloading")
                return "[${row(a, 1, "downloading")},$sibling,$others,$target]"
            }
            val before = inventory()
            val after = inventory(forced = true)
            for (stale in listOf(false, true)) {
                val wire = Wire(before, before, inventory(changed = stale), after, after, version = version)
                val client = client(wire)
                val review = requireNotNull(client.reviewAdmission(c))
                assertTrue(review.canForce)
                assertEquals(!upload, review.canWait)
                assertFalse(review.permits(RemoteAdmission.Mode.FORCE, setOf(b)))
                val outcome = withContext(ClientOperationWriteBoundary { }) {
                    client.applyAdmissionStep(review, RemoteAdmission.Mode.FORCE, emptySet(), emptySet())
                }
                if (stale) {
                    assertTrue(outcome is ClientOperationOutcome.Refused)
                    assertTrue(wire.writes.isEmpty())
                } else {
                    assertTrue(outcome is ClientOperationOutcome.Verified)
                    assertEquals(listOf("hashes=$c&value=true"), wire.writes)
                }
            }
            val oneSeed = "[${seed(b)},${seed(c, "stoppedUP")}]"
            val one = NativeQueue.Limit(true, 1)
            val totalOnly = RemoteAdmission.read(client(Wire()), Any(), c,
                NativeQueue(true, one, NativeQueue.Limit(true, 3), one), true, org.json.JSONArray(oneSeed), version)
            assertTrue(totalOnly.ready)
            assertTrue(totalOnly.canForce)
            assertFalse(totalOnly.canWait)
        }
    }

    @Test fun forceNeedsTwoCoherentReadsAndDoesNotResendDuringNativeTransition() = runBlocking {
        fun forced(state: String) = full(last = state).replace(row(c, 3, state),
            row(c, 3, state).replace("false", "true"))
        val live = forced("forcedDL")
        val wire = Wire(full(), full(), full(), forced("stoppedDL"), live, live)
        val client = client(wire)
        val plan = requireNotNull(client.reviewAdmission(c))
        withContext(ClientOperationWriteBoundary { }) {
            assertTrue(client.applyAdmissionStep(plan, RemoteAdmission.Mode.FORCE, emptySet(), emptySet())
                is ClientOperationOutcome.Verified)
        }
        assertEquals(listOf("hashes=$c&value=true"), wire.writes)
        assertEquals(6, wire.calls.count { it == "torrents/info" })
    }
}
