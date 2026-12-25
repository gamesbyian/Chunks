package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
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
class DelugeReviewedQueueTest {
    private val daemon = "reviewed-daemon"
    private val first = "a".repeat(40)
    private val second = "b".repeat(40)
    private val third = "c".repeat(40)

    private inner class Wire : DelugeReadOnlyRpc.Wire {
        var version = "2.2.0"
        var seeds = emptyMap<String, JSONObject>()
        var admission = false
        val states = mutableListOf("Downloading", "Seeding", "Paused")
        var limit = 1
        var exempt = false
        var expireRead = false
        var activityReads = 0
        var changeDuringReview = false
        var hybrid = false
        var limitState = "Paused"
        var magnetWithoutMetadata: String? = null
        var multipleHosts = false
        var loseReply = false
        var duplicateQueue = false
        var expireBeforeDaemon = false
        var order = listOf(first, second, third)
        var oldNativeRepliesAfterAcknowledgement = 0
        var staleReadbacks = 0
        var changeBystanderDuringMove = false
        var running = false
        private var bystanderChanged = false
        private var liveBytes = 0
        private var nextOrder: List<String>? = null
        val writes = mutableListOf<Pair<String, String>>()
        var logins = 0
        var seedingWrites = 0
        var download = -1.0
        var peers = -1
        var slots = -1
        var sequential = false
        var edgePieces = false
        var priorities = "[4]"

        override suspend fun exchange(request: DelugeReadOnlyRpc.Request): DelugeReadOnlyRpc.Response {
            val rpc = JSONObject(request.body.toString(Charsets.UTF_8))
            val id = rpc.getInt("id")
            val method = rpc.getString("method")
            val args = rpc.getJSONArray("params")
            fun result(value: String) = DelugeReadOnlyRpc.Response(200, """{"id":$id,"error":null,"result":$value}""")
            if (expireRead && method == "core.get_config_values") {
                expireRead = false
                return DelugeReadOnlyRpc.Response(200,
                    """{"id":$id,"error":{"code":1,"message":"Not authenticated"},"result":null}""")
            }
            return when (method) {
                "auth.login" -> {
                    logins++
                    DelugeReadOnlyRpc.Response(200, """{"id":1,"error":null,"result":true}""",
                        mapOf("Set-Cookie" to listOf("_session_id=disposable-queue; Path=/")))
                }
                "web.get_hosts" -> result("[[\"$daemon\",\"127.0.0.1\",58946,\"fixture\"]" +
                    (if (multipleHosts) ",[\"second-daemon\",\"127.0.0.1\",58947,\"fixture 2\"]" else "") + "]")
                "web.get_host_status" -> result("""["$daemon","Connected","$version"]""")
                "daemon.get_method_list" -> result("""["core.set_torrent_options","core.get_torrents_status","core.get_magnet_uri","core.queue_top","core.queue_up","core.queue_down","core.queue_bottom",
                    "core.get_config_values","core.set_config","core.resume_torrents","core.pause_torrents","core.remove_torrent"]""")
                "core.set_config" -> if (args.getJSONObject(0).has("dont_count_slow_torrents")) {
                    val change = args.getJSONObject(0)
                    assertEquals(1, change.length())
                    exempt = change.get("dont_count_slow_torrents") as Boolean
                    writes += method to exempt.toString()
                    result("true")
                } else {
                    seedingWrites++
                    DelugeReadOnlyRpc.Response(200,
                        """{"id":$id,"error":{"code":1,"message":"Not authenticated"},"result":null}""")
                }
                "core.get_config_values" -> if (args.getJSONArray(0).opt(0) == "stop_seed_at_ratio")
                    result("""{"stop_seed_at_ratio":false,"stop_seed_ratio":2,"remove_seed_at_ratio":false}""")
                else result("""{"max_active_downloading":$limit,"max_active_seeding":1,"max_active_limit":2,"dont_count_slow_torrents":$exempt}""")
                "core.pause_torrents", "core.resume_torrents" -> {
                    val ids = args.getJSONArray(0)
                    assertEquals(1, ids.length())
                    val key = ids.getString(0)
                    writes += method to key
                    states[order.indexOf(key)] = when {
                        method == "core.pause_torrents" -> "Paused"
                        states.first() == "Downloading" -> "Queued"
                        else -> "Downloading"
                    }
                    result("null")
                }
                "core.remove_torrent" -> {
                    assertEquals(false, args.get(1))
                    writes += method to args.getString(0)
                    throw IOException("Lost removal reply")
                }
                "core.get_torrents_status" -> {
                    assertTrue(request.searchBounded)
                    if (admission) {
                        val added = if (++activityReads > 1 && changeDuringReview) 1501 else 1500
                        return result(order.mapIndexed { index, key ->
                            val seed = index == 1
                            val state = states[index]
                            """"$key":{"name":"Fixture $index","state":"$state","time_added":$added,
                                "queue":${listOf(0, -1, 1)[index]},"is_finished":$seed,"is_seed":$seed,
                                "is_auto_managed":true,"stop_at_ratio":false,"remove_at_ratio":false,
                                "move_completed":false,"total_done":${if (seed) 100 else 0},"total_size":100,
                                "download_location":"/fixture","download_payload_rate":0,"upload_payload_rate":0,"ratio":0}"""
                        }.joinToString(",", "{", "}"))
                    }
                    if ("is_auto_managed" in args.getJSONArray(1).toString()) {
                        assertEquals(0, args.getJSONObject(0).length())
                        val automatic = ++activityReads == 1 || !changeDuringReview
                        return result("""{"$first":{"state":"Paused","queue":0,"time_added":1500,
                            "name":"Fixture","is_finished":false,"is_auto_managed":$automatic}}""")
                    }
                    val rows = order.mapIndexed { position, hash ->
                        val repeated = if (duplicateQueue) """"queue":0,""" else ""
                        val live = running && hash != second
                        val completed = if (live) ++liveBytes else if (bystanderChanged && hash == first) 16_384 else 0
                        """"$hash":{"state":"${if (live) "Downloading" else "Paused"}","is_seed":false,"is_finished":false,$repeated"queue":$position,"download_location":"/fixture","time_added":1500,"total_size":${if (hash == magnetWithoutMetadata) 0 else 32768},"total_done":$completed}"""
                    }
                    nextOrder?.let {
                        staleReadbacks++
                        if (staleReadbacks >= oldNativeRepliesAfterAcknowledgement) {
                            order = it
                            bystanderChanged = changeBystanderDuringMove
                            nextOrder = null
                        }
                    }
                    assertTrue("is_seed" in args.getJSONArray(1).toString())
                    assertTrue("is_finished" in args.getJSONArray(1).toString())
                    result((rows + seeds.map { (hash, row) -> JSONObject.quote(hash) + ":" + row }).joinToString(",", "{", "}"))
                }
                "core.get_torrent_status" -> {
                    assertEquals(second, args.getString(0))
                    result("""{"hash":"$second","time_added":123,"save_path":"/data","state":"$limitState",
                        "num_pieces":2,"total_wanted":32768,"file_priorities":$priorities,"is_finished":false,
                        "sequential_download":$sequential,"prioritize_first_last_pieces":$edgePieces,
                        "total_size":32768,"max_connections":$peers,"max_upload_slots":$slots,"max_download_speed":$download,"max_upload_speed":-1}""")
                }
                "core.set_torrent_options" -> {
                    assertEquals("""["$second"]""", args.getJSONArray(0).toString())
                    assertEquals(1, args.getJSONObject(1).length())
                    val option = args.getJSONObject(1)
                    val name = option.keys().next()
                    when (name) {
                        "prioritize_first_last_pieces" -> edgePieces = option.get(name) as Boolean
                        "sequential_download" -> sequential = option.get(name) as Boolean
                        "max_connections" -> peers = option.getInt(name)
                        "max_upload_slots" -> slots = option.getInt(name)
                        "max_download_speed" -> download = option.getDouble(name)
                        else -> error("Unknown setting")
                    }
                    writes += method to if (name == "max_download_speed") download.toString() else option.get(name).toString()
                    result("true")
                }
                "core.get_magnet_uri" -> {
                    val hash = args.getString(0)
                    val v2 = if (hybrid && hash == second) "&xt=urn:btmh:1220dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd" else ""
                    result(JSONObject.quote("magnet:?xt=urn:btih:$hash$v2&tr=http%3A%2F%2Ffixture.invalid%2Fsecret"))
                }
                "core.queue_up", "core.queue_down" -> {
                    val ids = args.getJSONArray(0)
                    assertEquals(1, ids.length())
                    val target = ids.getString(0)
                    writes += method to target
                    if (loseReply) throw IOException("Lost daemon reply")
                    if (expireBeforeDaemon) return DelugeReadOnlyRpc.Response(200,
                        """{"id":$id,"error":{"code":1,"message":"Not authenticated"},"result":null}""")
                    val current = order.indexOf(target)
                    val moved = order.toMutableList()
                    moved.add(current + if (method == "core.queue_up") -1 else 1, moved.removeAt(current))
                    if (oldNativeRepliesAfterAcknowledgement > 0) nextOrder = moved else order = moved
                    result("null")
                }
                else -> error("Unexpected Deluge method $method")
            }
        }
    }

    @Test fun aRunningTransferTakesItsOwnLimitsButNoPieceOrder() = runBlocking {
        val wire = Wire().apply { limitState = "Downloading" }
        val client = client(wire)
        withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
            val review = client.transferLimits(second)
            assertTrue(review.running && review.sequential == null && review.firstLast == null)
            wire.limitState = "Queued"
            assertTrue("the daemon may queue it meanwhile", client.changeTransferLimit(review, "download", 24576) is ClientOperationOutcome.Verified)
            for (field in listOf("sequential", "first-last"))
                assertTrue(client.changeTransferLimit(client.transferLimits(second), field, 1) is ClientOperationOutcome.Refused)
            wire.limitState = "Paused"
            val stopped = client.transferLimits(second)
            wire.limitState = "Downloading"
            assertTrue("a review of a stopped transfer ends when it runs",
                client.changeTransferLimit(stopped, "download", 0) is ClientOperationOutcome.Refused)
            wire.limitState = "Moving"
            assertTrue(runCatching { client.transferLimits(second) }.isFailure)
            assertEquals(listOf("24.0"), wire.writes.map { it.second })
        }
    }

    @Test fun olderDedicatedHostOffersStoppedSettingsWithoutRegistrationRemoval() = runBlocking {
        val wire = Wire().apply { version = "2.1.2.dev0" }
        val client = client(wire)
        wire.admission = true
        assertTrue(requireNotNull(client.reviewAdmission(third)).stopOnly)
        wire.admission = false
        withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
            for ((field, value) in listOf("download" to 24576L, "peers" to 17L, "upload-slots" to 17L,
                "sequential" to 1L, "sequential" to 0L, "first-last" to 1L, "first-last" to 0L)) {
                val review = client.transferLimits(second)
                assertEquals(wire.version, review.settingsVersion)
                assertTrue(field, client.changeTransferLimit(review, field, value) is ClientOperationOutcome.Verified)
            }
            val old = client.transferLimits(second)
            wire.version = "2.2.0"
            assertTrue(client.changeTransferLimit(old, "download", 0) is ClientOperationOutcome.Refused)
            wire.version = "2.1.2.dev0"
            wire.multipleHosts = true
            assertTrue(runCatching { client.transferLimits(second) }.isFailure)
        }
    }

    @Test fun stoppedLimitsRequireDedicatedSessionExactTopicAndFreshValues() = runBlocking {
        val wire = Wire()
        val client = client(wire)
        withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
            suspend fun apply(before: ClientTransferLimits, target: Long) =
                client.changeTransferLimit(before, "download", target)
            val firstReview = client.transferLimits(second)
            assertTrue(apply(firstReview, 24576) is ClientOperationOutcome.Verified)
            assertTrue(apply(firstReview, 0) is ClientOperationOutcome.Refused)
            val stale = client.transferLimits(second)
            wire.download = 25.0
            assertTrue(apply(stale, 0) is ClientOperationOutcome.Refused)
            val topic = client.transferLimits(second)
            wire.hybrid = true
            assertTrue(apply(topic, 0) is ClientOperationOutcome.Refused)
            wire.hybrid = false
            val host = client.transferLimits(second)
            wire.multipleHosts = true
            assertTrue(apply(host, 0) is ClientOperationOutcome.Refused)
            wire.multipleHosts = false
            assertTrue(apply(client.transferLimits(second), 0) is ClientOperationOutcome.Verified)
            assertEquals(listOf("24.0", "-1.0"), wire.writes.map { it.second })
            for (field in listOf("peers", "upload-slots")) {
                suspend fun count(n: Long) = client.changeTransferLimit(client.transferLimits(second), field, n)
                assertTrue(count(0) is ClientOperationOutcome.Refused)
                assertTrue(count(65_536) is ClientOperationOutcome.Refused)
                assertTrue(count(17) is ClientOperationOutcome.Verified)
                assertEquals(if (field == "peers") 17 else -1, wire.peers)
                assertEquals(if (field == "upload-slots") 17 else -1, wire.slots)
                assertTrue(count(-1) is ClientOperationOutcome.Verified)
            }
            val transfer = client.transferLimits(second)
            wire.edgePieces = true
            assertTrue(client.changeTransferLimit(transfer, "sequential", 1) is ClientOperationOutcome.Refused)
            assertTrue(client.transferLimits(second).sequential == null)
            wire.edgePieces = false
            for (flag in listOf(1L, 0L)) {
                assertTrue(client.changeTransferLimit(client.transferLimits(second), "sequential", flag)
                    is ClientOperationOutcome.Verified)
                assertEquals(flag == 1L, wire.sequential)
            }
            val original = client.transferLimits(second)
            assertEquals(false, original.firstLast)
            wire.sequential = true
            assertTrue(client.changeTransferLimit(original, "first-last", 1) is ClientOperationOutcome.Refused)
            assertNull(client.transferLimits(second).firstLast)
            wire.sequential = false
            for (invalid in listOf("[]", "[0,4]", "[7]", "[\"4\"]")) {
                wire.priorities = invalid
                assertTrue(client.changeTransferLimit(client.transferLimits(second), "first-last", 1)
                    is ClientOperationOutcome.Refused)
            }
            wire.priorities = "[4]"
            for (flag in listOf(1L, 0L)) {
                assertTrue(client.changeTransferLimit(client.transferLimits(second), "first-last", flag)
                    is ClientOperationOutcome.Verified)
                assertEquals(flag == 1L, wire.edgePieces)
                assertFalse(wire.sequential)
            }
            assertEquals(10, wire.writes.size)
        }
    }

    @Test fun slowExemptionUsesOneBooleanOnTheSelectedDaemon() = runBlocking {
        val wire = Wire()
        val c = client(wire)
        val before = requireNotNull(c.nativeQueue())
        assertEquals(false, before.exemptSlow)
        val change = ClientQueueEditor(c, 1, 0).apply(before, QueueField.EXEMPT_SLOW, QueueTarget.Switch(true))
        assertTrue(change is SettingEditOutcome.Verified)
        assertEquals(listOf("core.set_config" to "true"), wire.writes)
    }

    private fun client(wire: Wire) = DelugeClient(RemoteCredentials("https://deluge.invalid/json", "", "fixture"),
        daemon, wire)

    @Test fun expiredSessionCannotReplayASeedingLimitWithoutCheckingRemovalAgain() = runBlocking {
        val wire = Wire()
        val client = client(wire)
        val reviewed = requireNotNull(client.nativeSeedingLimits())
        val result = ClientSeedingLimitEditor(client).apply(reviewed, SeedingLimitField.RATIO,
            SeedingLimitTarget.Ratio(java.math.BigDecimal("1.75")))
        assertTrue(result is SettingEditOutcome.Refused)
        assertEquals(1, wire.seedingWrites)
        assertEquals(1, wire.logins)
    }

    @Test fun stoppedSeedsAreCheckedBeforeMovesAndExcludedFromNumberedDownloads(): Unit = runBlocking {
        val seedHash = "d".repeat(40)
        fun seed() = JSONObject("""{"state":"Paused","is_seed":true,"is_finished":true,"queue":-1,
            "download_location":"/fixture","time_added":1500,"total_size":32768,"total_done":32768}""")
        for (build in delugeQueueOrderVersions) {
            val wire = Wire().apply { version = build; seeds = mapOf(seedHash to seed(), "e".repeat(40) to seed()) }
            val account = client(wire)
            val review = account.queueRoster()
            assertEquals(3, review.size)
            assertEquals(2, review.excludedSeeds)
            assertTrue(review.outsideDownloadOrder(seedHash))
            assertEquals(null, review.move(seedHash, QueueOrderMove.FRONT))
            withContext(ClientOperationWriteBoundary {}) {
                wire.seeds.getValue(seedHash).put("time_added", 1501)
                assertTrue(account.moveInStoppedQueue(third, review, QueueOrderMove.EARLIER) is ClientOperationOutcome.Refused)
                wire.seeds.getValue(seedHash).put("time_added", 1500)
                assertTrue(account.moveInStoppedQueue(third, review, QueueOrderMove.EARLIER) is ClientOperationOutcome.Verified)
            }
            assertEquals(listOf("core.queue_up" to third), wire.writes)
            for (invalid in listOf(seed().put("is_finished", false),
                seed().put("is_seed", "true"), seed().put("total_done", 1), seed().put("queue", 3))) {
                wire.seeds = mapOf(seedHash to invalid)
                assertTrue(runCatching { account.queueRoster() }.exceptionOrNull() is IOException)
            }
        }
    }

    @Test fun admissionRejectsMixedTopicsSharedHostAndRegistrationDrift() = runBlocking {
        repeat(3) { index ->
            val wire = Wire().apply {
                admission = true
                hybrid = index == 0
                multipleHosts = index == 1
                changeDuringReview = index == 2
            }
            assertTrue(runCatching { client(wire).reviewAdmission(third) }.isFailure)
            assertTrue(wire.writes.isEmpty())
        }
        val wire = Wire().apply { admission = true; exempt = true }
        assertTrue(!requireNotNull(client(wire).reviewAdmission(third)).ready)
    }

    @Test fun suggestionRespectsBothCapacityLimitsExistingChoicesAndExclusions() = runBlocking {
        for (downloadLimit in listOf(1, 2)) {
            val wire = Wire().apply { admission = true; limit = downloadLimit }
            val plan = requireNotNull(client(wire).reviewAdmission(third))
            assertEquals(first, plan.suggestStop(emptySet(), emptySet())?.hash)
            assertEquals(null, plan.suggestStop(setOf(first), emptySet()))
            assertEquals(null, plan.suggestStop(emptySet(), setOf(first, second)))
            assertEquals(null, plan.suggestStop(setOf(first), setOf(first)))
            assertEquals(if (downloadLimit == 1) null else second, plan.suggestStop(emptySet(), setOf(first))?.hash)
            assertEquals(if (downloadLimit == 1) first else null, plan.suggestStop(setOf(second), emptySet())?.hash)
            assertTrue(wire.writes.isEmpty())
        }
    }

    @Test fun earlierBuildCanWaitOrPauseAndResumeButCannotRemoveOrSwitchVersion() = runBlocking {
        for (mode in listOf(RemoteAdmission.Mode.WAIT, RemoteAdmission.Mode.MAKE_ROOM)) {
            val wire = Wire().apply { admission = true; version = "2.1.2.dev0" }
            val account = client(wire)
            val plan = requireNotNull(account.reviewAdmission(third))
            assertTrue(plan.canWait && !plan.canForce && plan.stopOnly)
            withContext(ClientOperationWriteBoundary {}) {
                assertTrue(account.applyAdmissionStep(plan, RemoteAdmission.Mode.MAKE_ROOM, setOf(first),
                    emptySet(), setOf(first)) is ClientOperationOutcome.Refused)
                wire.version = "2.2.0"
                assertTrue(account.applyAdmissionStep(plan, RemoteAdmission.Mode.WAIT, emptySet(), emptySet())
                    is ClientOperationOutcome.Refused)
                assertTrue(wire.writes.isEmpty())
                wire.version = "2.1.2.dev0"
                val stops = if (mode == RemoteAdmission.Mode.WAIT) emptySet() else setOf(first)
                if (stops.isNotEmpty()) {
                    assertTrue(account.applyAdmissionStep(plan, mode, stops, emptySet()) is ClientOperationOutcome.Verified)
                    assertEquals(listOf("core.pause_torrents" to first), wire.writes)
                }
                assertTrue(account.applyAdmissionStep(plan, mode, stops, stops) is ClientOperationOutcome.Verified)
                assertEquals("core.resume_torrents" to third, wire.writes.last())
                assertEquals(stops.size + 1, wire.writes.size)
            }
        }
    }

    @Test fun admissionBindsLimitsAccountAndSessionAndNeverReplaysUnconfirmedRemoval() = runBlocking {
        repeat(4) { index ->
            val wire = Wire().apply { admission = true }
            val account = client(wire)
            val plan = requireNotNull(account.reviewAdmission(third))
            assertTrue(plan.canWait && !plan.canForce && plan.downloads == 1 && plan.seeds == 1)
            val mode = RemoteAdmission.Mode.MAKE_ROOM
            assertTrue(!plan.permits(mode, setOf(second)))
            if (index == 0) wire.limit = 2
            if (index == 1) wire.expireRead = true
            val current = if (index == 2) client(wire) else account
            var boundaries = 0
            val result = withContext(ClientOperationWriteBoundary { boundaries++ }) {
                current.applyAdmissionStep(plan, mode, setOf(first, second), emptySet(), setOf(second))
            }
            if (index == 3) {
                assertTrue(result is ClientOperationOutcome.Uncertain)
                assertEquals(1, boundaries)
                assertEquals(listOf("core.remove_torrent" to second), wire.writes)
            } else {
                assertTrue(result is ClientOperationOutcome.Refused)
                assertEquals(0, boundaries)
                assertTrue(wire.writes.isEmpty())
            }
        }
    }

    @Test fun queueLimitReviewNeedsTwoConsistentBoundedReadsFromSelectedDaemon() = runBlocking {
        for (changed in listOf(false, true)) {
            val wire = Wire().apply { changeDuringReview = changed }
            assertEquals(!changed, client(wire).queueLimitActivity() != null)
            assertEquals(2, wire.activityReads)
            assertTrue(wire.writes.isEmpty())
        }
    }

    @Test fun olderDaemonMovesPausedDownloadsAndRejectsVersionDrift() = runBlocking {
        val wire = Wire().apply { version = "2.1.2.dev0" }
        val client = client(wire)
        withContext(ClientOperationWriteBoundary {}) {
            assertTrue(client.moveInStoppedQueue(third, client.queueRoster(), QueueOrderMove.EARLIER)
                is ClientOperationOutcome.Verified)
            val review = client.queueRoster()
            wire.version = "2.2.0"
            assertTrue(client.moveInStoppedQueue(third, review, QueueOrderMove.LATER)
                is ClientOperationOutcome.Refused)
        }
        assertEquals(listOf("core.queue_up" to third), wire.writes)
    }

    @Test fun aStoppedMagnetWithoutMetadataKeepsItsPlaceAndDoesNotBlockTheQueue() = runBlocking {
        val wire = Wire().apply { magnetWithoutMetadata = first }
        val client = client(wire)
        val before = client.queueRoster()
        assertEquals(1, before.position(first))
        assertTrue(withContext(ClientOperationWriteBoundary {}) { client.moveInStoppedQueue(third, before, QueueOrderMove.EARLIER) }
            is ClientOperationOutcome.Verified)
        assertEquals(listOf(first, third, second), wire.order)
    }

    @Test fun exactV1TopicsAllowOneAdjacentWriteAndCompleteReadback() = runBlocking {
        val wire = Wire()
        val client = client(wire)
        val before = client.queueRoster()
        assertEquals(3, before.position(third))
        var journaled = 0
        val outcome = withContext(ClientOperationWriteBoundary {
            assertTrue(wire.writes.isEmpty())
            journaled++
        }) { client.moveInStoppedQueue(third, before, QueueOrderMove.EARLIER) }
        assertTrue(outcome is ClientOperationOutcome.Verified)
        assertEquals(1, journaled)
        assertEquals(listOf("core.queue_up" to third), wire.writes)
        assertEquals(listOf(first, third, second), wire.order)
        assertEquals(2, client.queueRoster().position(third))
    }

    @Test fun asynchronousAcknowledgementAllowsReadBackWithoutAnotherNativeWrite() = runBlocking {
        // An unchanged first observation includes both reads around the identity check.
        val wire = Wire().apply { oldNativeRepliesAfterAcknowledgement = 2 }
        val client = client(wire)
        val before = client.queueRoster()
        var journaled = 0
        val outcome = withContext(ClientOperationWriteBoundary { journaled++ }) {
            client.moveInStoppedQueue(third, before, QueueOrderMove.EARLIER)
        }
        assertTrue(outcome is ClientOperationOutcome.Verified)
        assertEquals(1, journaled)
        assertEquals(2, wire.staleReadbacks)
        assertEquals(listOf("core.queue_up" to third), wire.writes)
        assertEquals(listOf(first, third, second), wire.order)
    }

    @Test fun identityBracketCanConfirmOnlyTheExactAuthorizedAsynchronousTransition() = runBlocking {
        for (bystanderChanged in listOf(false, true)) {
            val wire = Wire().apply {
                oldNativeRepliesAfterAcknowledgement = 1
                changeBystanderDuringMove = bystanderChanged
            }
            val client = client(wire)
            val before = client.queueRoster()
            val outcome = withContext(ClientOperationWriteBoundary { }) {
                client.moveInStoppedQueue(third, before, QueueOrderMove.EARLIER)
            }
            if (bystanderChanged) assertTrue(outcome is ClientOperationOutcome.Uncertain)
            else assertTrue(outcome is ClientOperationOutcome.Verified)
            assertEquals(listOf("core.queue_up" to third), wire.writes)
        }
    }

    @Test fun ambiguousIdentitySharedWebUiAndDuplicatePositionFieldsRefuseBeforeWrite() = runBlocking {
        for (wire in listOf(Wire().apply { multipleHosts = true },
            Wire().apply { duplicateQueue = true })) {
            val result = runCatching { client(wire).queueRoster() }
            assertTrue(result.exceptionOrNull() is IOException)
            assertTrue(wire.writes.isEmpty())
        }
    }

    @Test fun onlyTheMovedJobNeedsAVersionOneTopicInALargeRunningQueue() = runBlocking {
        val wire = Wire().apply { running = true; hybrid = true }
        val extra = (0 until 60).map { "%040x".format(it + 1) }
        wire.seeds = extra.associateWith { JSONObject("""{"state":"Seeding","is_seed":false,"is_finished":true,"queue":-1,
            "download_location":"/fixture","time_added":1500,"total_size":32768,"total_done":100}""") }
        val client = client(wire)
        val review = client.queueRoster()
        assertEquals(60, review.excludedSeeds)
        assertEquals(62, review.notStopped)
        withContext(ClientOperationWriteBoundary {}) {
            assertTrue(client.moveInStoppedQueue(second, review, QueueOrderMove.EARLIER) is ClientOperationOutcome.Refused)
            assertTrue(wire.writes.isEmpty())
            assertTrue(client.moveInStoppedQueue(third, review, QueueOrderMove.EARLIER) is ClientOperationOutcome.Verified)
        }
        assertEquals(listOf("core.queue_up" to third), wire.writes)
    }

    @Test fun lostAndRejectedRepliesNeverRepeatTheNativeMove() = runBlocking {
        for (wire in listOf(Wire().apply { loseReply = true }, Wire().apply { expireBeforeDaemon = true })) {
            val client = client(wire)
            val before = client.queueRoster()
            val outcome = withContext(ClientOperationWriteBoundary { }) {
                client.moveInStoppedQueue(third, before, QueueOrderMove.EARLIER)
            }
            assertTrue(outcome is ClientOperationOutcome.Uncertain)
            assertEquals(1, wire.logins)
            assertEquals(listOf("core.queue_up" to third), wire.writes)
        }
    }
}
