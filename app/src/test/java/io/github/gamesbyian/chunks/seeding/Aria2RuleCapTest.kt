package io.github.gamesbyian.chunks.seeding

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.rpc.Aria2ReadOnlyRpcTest
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Aria2RuleCapTest {
    @Test fun newRegistrationsOnlyAndNoReplayAfterLostReply(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val endpoint = "https://example.invalid/jsonrpc"
        val profile = RemoteBackendIdentity.of(RemoteBackendKind.ARIA2, endpoint, "").value
        val environment = RemoteSeeding.protocolEnvironment(profile)
        val authority = "aria2-rule-caps:$profile"
        val toggle = RemoteSeeding.EnforcementSwitch(context)
        val receipts = ProtocolOperationReceiptOwner()
        val rule = SeedingRule("one", "Cap", false, setOf("example.org"),
            policy = SeedingPolicy(uploadLimit = RateLimit.parse("24 KiB/s").getOrThrow()),
            environments = setOf(environment))
        assertTrue(SeedingRuleStore(context).save(SeedingRuleStore.Snapshot(listOf(rule), emptyMap())))
        val trackers = JSONArray(listOf(listOf("https://tracker.example.org/passkey")))
        val bt = JSONObject().put("info", JSONObject().put("name", "One")).put("announceList", trackers)
        val row = JSONObject().put("gid", "a123000000000001").put("status", "paused")
            .put("infoHash", "ab".repeat(20)).put("bittorrent", bt).put("dir", "/fixture")
            .put("seeder", "false").put("totalLength", "32768").put("completedLength", "0")
            .put("uploadLength", "0").put("downloadSpeed", "0").put("uploadSpeed", "0")
        val other = JSONObject().put("gid", "b123000000000002").put("status", "paused")
        val fixture = Aria2ReadOnlyRpcTest.Fixture(row, other, expectedStatusFields = setOf("bittorrent"))
        fixture.options = JSONObject().put("max-overall-download-limit", "0").put("max-overall-upload-limit", "0")
        val options = JSONObject().put("max-download-limit", "0").put("max-upload-limit", "0").put("bt-max-peers", "55")
        fixture.jobOptions = options
        val rpc = Aria2Rpc(endpoint, "fixture-test-secret", fixture.wire)
        suspend fun tick(token: String) = RemoteSeeding.tickAria2(context, profile, authority, token,
            requireNotNull(rpc.inspectForCatalog().ruleCaps), { true }, receipts)
        assertEquals(RemoteSeeding.Tick.NOT_RUN, tick("off"))
        assertTrue(toggle.setAriaCaps(authority, true))
        val token = requireNotNull(toggle.ariaActivation(authority))
        repeat(2) { assertEquals(RemoteSeeding.Tick.NO_WRITE, tick(token)) }
        row.put("infoHash", "cd".repeat(20)).put("gid", "c123000000000003")
        fixture.lostReply = true
        val recorded = mutableListOf<List<Any>>()
        TransferActionLog.sink = object : TransferActionLog.Sink {
            override fun requested(environment: String, identity: String, kind: TransferActionKind,
                                   origin: TransferActionOrigin): Long {
                recorded += listOf(environment, identity, kind, origin)
                return recorded.size.toLong()
            }
            override fun settled(id: Long, result: TransferActionResult) { recorded += listOf(id, result) }
        }
        assertEquals(RemoteSeeding.Tick.STOP_ATTEMPTED, tick(token))
        assertEquals(listOf("max-upload-limit" to "24576"), fixture.writes)
        TransferActionLog.sink = null
        assertEquals(listOf(listOf(profile, "cd".repeat(20), TransferActionKind.LIMIT, TransferActionOrigin.SEEDING),
            listOf(1L, TransferActionResult.UNCERTAIN)), recorded)
        fixture.lostReply = false
        options.put("max-upload-limit", "65536")
        assertEquals(RemoteSeeding.Tick.NO_WRITE, tick(token))
        options.put("max-upload-limit", "24576")
        assertEquals(RemoteSeeding.Tick.NO_WRITE, tick(token))
        row.put("gid", "d123000000000004")
        bt.put("announceList", JSONArray(listOf(listOf("https://elsewhere.invalid/announce"))))
        options.put("max-upload-limit", "0")
        assertEquals(RemoteSeeding.Tick.NO_WRITE, tick(token))
        assertTrue(toggle.setAriaCaps(authority, false))
        row.put("infoHash", "ef".repeat(20))
        bt.put("announceList", trackers)
        assertTrue(toggle.setAriaCaps(authority, true))
        val next = requireNotNull(toggle.ariaActivation(authority))
        assertEquals(RemoteSeeding.Tick.NOT_RUN, tick(token))
        repeat(2) { assertEquals(RemoteSeeding.Tick.NO_WRITE, tick(next)) }
        fixture.session = "b".repeat(40)
        row.put("infoHash", "12".repeat(20))
        repeat(2) { assertEquals(RemoteSeeding.Tick.NO_WRITE, tick(next)) }
        assertEquals(1, fixture.writes.size)
        // Limits chosen at Add belong to that registration only; another job still takes the saved rule.
        row.put("infoHash", "34".repeat(20)).put("gid", "e123000000000005")
        SeedingAddChoice.keepNative(context, profile, "34".repeat(20), "e123000000000005")
        assertEquals(RemoteSeeding.Tick.NO_WRITE, tick(next))
        assertEquals(1, fixture.writes.size)
        row.put("gid", "f123000000000006")
        assertEquals(RemoteSeeding.Tick.STOP_ATTEMPTED, tick(next))
        assertEquals(2, fixture.writes.size)
        // A magnet's choice is kept for its payload job, also after its metadata record is cleared.
        val payload = "a923000000000009"
        row.put("infoHash", "56".repeat(20)).put("gid", payload)
        SeedingAddChoice.keepNative(context, profile, "56".repeat(20), "a823000000000008")
        val read = requireNotNull(rpc.inspectForCatalog().ruleCaps)
        val linked = Aria2Rpc.RuleCaps(read, mapOf("a823000000000008" to payload))
        assertEquals(RemoteSeeding.Tick.NO_WRITE, RemoteSeeding.tickAria2(context, profile, authority, next, linked,
            { true }, receipts))
        assertEquals(RemoteSeeding.Tick.NO_WRITE, tick(next))
        assertEquals(2, fixture.writes.size)
    }
}
