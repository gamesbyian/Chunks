package io.github.gamesbyian.chunks.snapshots

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider
import io.github.gamesbyian.chunks.rpc.*
import java.io.File
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** O209: Transmission and Deluge inventories hold only hashes the client's own magnets prove to be plain v1. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h2000dp")
class ListedClientInventoryTest {
    @get:Rule val rule = createComposeRule()
    private val plain = "a1".repeat(20)
    private val hybrid = "b2".repeat(20)
    private val shortened = "c3".repeat(20)
    private val other = "d4".repeat(20)
    private val names = linkedMapOf(other to "Other", plain to "Plain", hybrid to "Hybrid", shortened to "Shortened")
    private val waiting = mutableSetOf<String>()
    private val secret = "https://tracker.invalid/passkey123/announce"
    private val calls = CopyOnWriteArrayList<JSONObject>()
    private fun magnet(hash: String) = when (hash) {
        hybrid -> "magnet:?xt=urn:btih:$hash&xt=urn:btmh:1220${"e5".repeat(32)}"
        shortened -> "magnet:?xt=urn:btmh:1220$hash${"0".repeat(24)}"
        else -> "magnet:?xt=urn:btih:$hash"
    } + "&tr=" + java.net.URLEncoder.encode(secret, "UTF-8")

    private val client = TransmissionClient(RemoteCredentials("https://fixture.example/transmission/rpc", "user", "fixture"),
        TransmissionReadOnlyRpc.Wire { request ->
            if (request.csrfSession == null) return@Wire TransmissionReadOnlyRpc.Response(409,
                mapOf("X-Transmission-Session-Id" to listOf("fixture-token")), "")
            val body = JSONObject(request.body.decodeToString())
            assertEquals("only reads", "torrent-get", body.getString("method"))
            calls += body
            val ids = body.getJSONObject("arguments").optJSONArray("ids")?.let { a -> (0 until a.length()).map(a::getString) }
            val rows = JSONArray()
            for ((hash, name) in names) if (ids == null || hash in ids) rows.put(JSONObject().put("hashString", hash)
                .put("name", name).put("status", 0).put("id", 1).put("totalSize", 5).put("downloadDir", "/private/folder")
                .put("magnetLink", magnet(hash)).put("metadataPercentComplete", if (hash in waiting) 0.5 else 1))
            TransmissionReadOnlyRpc.Response(200, emptyMap(), JSONObject().put("result", "success")
                .put("arguments", JSONObject().put("torrents", rows)).toString())
        })
    private val source = SnapshotManifestV1.Source.TRANSMISSION

    @Test fun onlyProvenV1JobsAreRecordedAndNothingPrivateIs() = runBlocking<Unit> {
        val capture = captureListedInventory(InventoryRoster.of(source, client), null, Instant.EPOCH, { true })
        assertEquals(4, capture.sourceCount)
        assertEquals(setOf(plain, other), capture.manifest.items.map { it.infoHashV1 }.toSet())
        assertEquals(setOf(hybrid, shortened), capture.omitted.map { it.identity }.toSet())
        val bytes = capture.toArchive()
        val text = SnapshotArchiveV1.decode(bytes).manifestJson.decodeToString()
        for (hidden in listOf("passkey123", "/private/folder", "fixture", "magnet:?")) assertFalse(hidden, hidden in text)
        val checked = SnapshotManifestV1.decode(bytes)
        assertEquals(capture.manifest, checked.manifest)
        assertEquals(0, checked.restorableCount)
        assertFalse(checked.requiresSensitiveExportWarning)
        // The client listing the same jobs in another order is not a change.
        val moved = names.remove(other)!!
        names[other] = moved
        assertEquals(capture, captureListedInventory(InventoryRoster.of(source, client), null, Instant.EPOCH, { true }))
        waiting += other
        assertEquals(listOf(plain), captureListedInventory(InventoryRoster.of(source, client), null, Instant.EPOCH, { true }).manifest.items.map { it.infoHashV1 })
        // An inventory cannot carry a magnet, and a magnet snapshot cannot carry an inventory.
        val mixed = listOf(checked.manifest.items.first(), SnapshotManifestV1.Item(other, "Other",
            SnapshotManifestV1.Recovery.MAGNET, magnet(other)))
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotManifestV1.encode(checked.manifest.copy(items = mixed), emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotManifestV1.encode(checked.manifest.copy(items = emptyList()), emptyMap())
        }
    }

    @Test fun aSelectionIsExactAndAChangeDuringTheReadStopsIt() = runBlocking<Unit> {
        suspend fun take(chosen: Map<String, String>?, during: () -> Unit = {}) = runCatching {
            captureListedInventory(InventoryRoster.of(source, client), chosen, Instant.EPOCH, { true }) { _, _ -> during() }
        }
        assertEquals(listOf(plain), take(mapOf(plain to "Plain")).getOrThrow().manifest.items.map { it.infoHashV1 })
        assertTrue(take(mapOf(plain to "Renamed")).isFailure)
        assertTrue("a chosen job without proof is not silently dropped", take(mapOf(plain to "Plain", hybrid to "Hybrid")).isFailure)
        assertTrue(take(emptyMap()).isFailure)
        assertTrue(take(null) { names[plain] = "Replaced" }.isFailure)
        assertTrue(take(null) { names["f6".repeat(20)] = "New" }.isFailure)
    }

    @Test fun aSelectionRequiresOneUnchangedObservedJobForEachHash() = runBlocking<Unit> {
        val selected = InventoryEntry(plain, "Plain")
        val unselected = InventoryEntry(other, "Other")
        suspend fun capture(before: List<InventoryEntry>, after: List<InventoryEntry>) = runCatching {
            var reads = 0
            val roster = InventoryRoster(source, { if (reads++ == 0) before else after }) { rows, _ -> rows.map { it.hash }.toSet() }
            captureListedInventory(roster, mapOf(plain to "Plain"), Instant.EPOCH, { true })
        }
        val same = capture(listOf(selected, unselected), listOf(unselected.copy(name = "Renamed"), selected))
        assertEquals(listOf(plain), same.getOrThrow().manifest.items.map { it.infoHashV1 })
        assertTrue(capture(listOf(selected, selected.copy(name = "Competing")), listOf(selected)).isFailure)
        assertTrue(capture(listOf(selected), listOf(selected, selected.copy(name = "Competing"))).isFailure)
        assertTrue(capture(listOf(selected), listOf(selected.copy(unresolved = true))).isFailure)
    }

    @Test fun aClientLargerThanOneFileIsCoveredInParts() = runBlocking<Unit> {
        val jobs = (1..1100).map { InventoryEntry(it.toString(16).padStart(40, '0'), "Job $it") }.shuffled()
        val roster = InventoryRoster(source, { jobs }) { rows, _ -> rows.map { it.hash }.toSet() }
        val whole = runCatching { captureListedInventory(roster, null, Instant.EPOCH, { true }) }.exceptionOrNull()
        assertEquals(1100, (whole as TooManyForOneSnapshot).count)
        var keyReads = 0
        val parts = SnapshotInventoryCaptureV1.parts(jobs.map { it.hash to it.name }) {
            keyReads++
            it.first
        }
        assertEquals(jobs.size, keyReads)
        assertEquals(listOf(512, 512, 76), parts.map { it.size })
        assertEquals(parts, SnapshotInventoryCaptureV1.parts(jobs.reversed().map { it.hash to it.name }) { it.first })
        val recorded = parts.flatMap { part ->
            SnapshotManifestV1.decode(captureListedInventory(roster, part.toMap(), Instant.EPOCH, { true }).toArchive())
                .manifest.items.map { it.infoHashV1 }
        }
        assertEquals(jobs.map { it.hash }.toSet(), recorded.toSet())
        assertEquals(1100, recorded.size)
    }

    @Test fun partsAreSelectedOneAfterAnother() {
        var chosen by androidx.compose.runtime.mutableStateOf<Map<String, String>>(emptyMap())
        val items = (1..600).map { it.toString(16).padStart(40, '0') to "Job $it" }
        rule.setContent { androidx.compose.foundation.layout.Column { SnapshotSelection(items, chosen, true, parts = true) { chosen = it } } }
        rule.onNodeWithText("Select part 1 of 2").performClick()
        rule.runOnIdle { assertEquals(512, chosen.size) }
        rule.onNodeWithText("Select part 2 of 2").performClick()
        rule.runOnIdle { assertEquals(items.drop(512).toMap(), chosen) }
        rule.onNodeWithText("Clear snapshot selection").performClick()
        rule.onNodeWithText("Select part 1 of 2").assertExists()
    }

    @Test fun delugeProvesEachHashAndAnOldDaemonProvesNone() = runBlocking<Unit> {
        val host = "a".repeat(32)
        fun deluge(methods: String) = DelugeClient(RemoteCredentials("https://fixture.example/json", "", "fixture"), host,
            DelugeReadOnlyRpc.Wire { request ->
                val body = JSONObject(request.body.decodeToString())
                val method = body.getString("method")
                val result: Any = when (method) {
                    "auth.login", "web.connected" -> true
                    "web.get_hosts" -> JSONArray("""[["$host","127.0.0.1",58846,"localclient"]]""")
                    "web.get_host_status" -> JSONArray("""["$host","Connected","2.1.1"]""")
                    "daemon.get_method_list" -> JSONArray(methods)
                    "core.get_torrents_status" -> JSONObject().also { rows ->
                        val ids = body.getJSONArray("params").getJSONObject(0).getJSONArray("id")
                        for (i in 0 until ids.length()) rows.put(ids.getString(i),
                            JSONObject().put("num_pieces", if (ids.getString(i) in waiting) 0 else 3))
                    }
                    "core.get_magnet_uri" -> magnet(body.getJSONArray("params").getString(0))
                    else -> error("Unexpected call $method")
                }
                DelugeReadOnlyRpc.Response(200, JSONObject().put("id", body.get("id")).put("error", JSONObject.NULL)
                    .put("result", result).toString(), if (method == "auth.login")
                    mapOf("Set-Cookie" to listOf("_session_id=" + "b".repeat(40) + "; Path=/")) else emptyMap())
            })
        val both = """["core.get_magnet_uri","core.get_torrents_status"]"""
        val many = names.keys + (1..20).map { it.toString(16).padStart(40, '0') }
        val progress = mutableListOf<Int>()
        assertEquals(many - hybrid - shortened, deluge(both).provenV1(many.toList()) { progress += it })
        assertEquals((1..many.size).toList(), progress)
        waiting += plain
        assertEquals("no metadata yet, so it may still be a hybrid", setOf(other), deluge(both).provenV1(names.keys.toList()))
        assertEquals(emptySet<String>(), deluge("""["core.get_torrents_status"]""").provenV1(names.keys.toList()))
    }

    @Test fun nothingIsSharedWhenTheClientChangedAfterReview() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val app = shadowOf(context)
        val folder = OwnedDiagnosticExportProvider.folder(context)
        rule.setContent { androidx.compose.foundation.layout.Column { ListedClientInventory(client, "Transmission") { true } } }
        fun await(text: String) = rule.waitUntil(10_000) {
            rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue("nothing is read before the person asks", calls.isEmpty())
        rule.onNodeWithText("Prepare Transmission inventory").performClick()
        await("Observed 4 · recorded 2 · left out 2")
        names[other] = "Renamed since"
        rule.onNodeWithText("Share inventory file").performClick()
        await("Could not confirm an unchanged list")
        assertNull(app.peekNextStartedActivity())
        rule.onNodeWithText("Prepare Transmission inventory").performClick()
        await("Observed 4 · recorded 2 · left out 2")
        val before = folder.list().orEmpty().toSet()
        rule.onNodeWithText("Share inventory file").performClick()
        await("Opened sharing for one inventory")
        assertNotNull(app.nextStartedActivity)
        val written = File(folder, (folder.list().orEmpty().toSet() - before).single())
        assertEquals(setOf("Plain", "Renamed since"),
            SnapshotManifestV1.decode(written.readBytes()).manifest.items.map { it.originalName }.toSet())
    }
}
