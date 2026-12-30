package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.AddFileChoices
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.ActivityOptionsCompat
import io.github.gamesbyian.chunks.ClientBatchResult
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.rpc.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h1600dp")
class ClientBackupRestoreTest {
    @get:Rule val rule = createComposeRule()
    private val receipts = ProtocolOperationReceiptOwner()
    private val definitions = listOf("one", "two", "three").associateWith { name ->
        ("d4:infod5:filesld6:lengthi2e4:pathl1:aeed6:lengthi2e4:pathl1:beee4:name${name.length}:${name}" +
            "12:piece lengthi16384e6:pieces20:01234567890123456789ee").toByteArray()
    }
    private val hashes = definitions.mapValues { TorrentMetainfoReader.preview(it.value).infoHashV1 }
    private val archive = SnapshotManifestV1.decode(SnapshotManifestV1.encode(SnapshotManifestV1.Manifest(
        "chunks-android", "2026-12-24T00:00:00Z", SnapshotManifestV1.Source.LOCAL,
        definitions.keys.map { name ->
            SnapshotManifestV1.Item(hashes.getValue(name), name, SnapshotManifestV1.Recovery.METAINFO,
                settings = SnapshotManifestV1.Settings("Named one", listOf(SnapshotFilePriorities.Level.SKIP, SnapshotFilePriorities.Level.HIGH))
                    .takeIf { name == "one" })
        }.sortedBy { it.infoHashV1 }), hashes.entries.associate { it.value to definitions.getValue(it.key) }))
    private val me = "c".repeat(64)
    private val client = Fake()
    private val names = mutableListOf<Pair<String, String>>()

    private class Fake : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        val jobs = LinkedHashMap<String, ClientTorrent>()
        val levels = HashMap<String, MutableMap<Int, ClientFilePriority>>()
        val adds = mutableListOf<ClientAddRequest>()
        var onAdd: (String) -> Unit = {}
        var missing = setOf(ClientCapability.ADD_WITH_FILE_CHOICES)
        override suspend fun session() = ClientSessionInfo(kind, "5", "/d", ClientCapability.entries.toSet() - missing,
            filePriorities = ClientFilePriority.entries.toSet() - ClientFilePriority.LOW)
        override suspend fun torrents() = jobs.values.toList()
        override suspend fun torrent(hash: String) = jobs[hash]
        override suspend fun files(hash: String) = listOf("a", "b").mapIndexed { i, path ->
            ClientFile(i, "${jobs.getValue(hash).name}/$path", 2, 0, levels[hash]?.get(i) ?: ClientFilePriority.NORMAL) }
        override suspend fun add(request: ClientAddRequest) {
            adds += request
            onAdd(request.source.infoHash)
            jobs[request.source.infoHash] = ClientTorrent(request.source.infoHash, (request.source as? ClientAddSource.TorrentFile)?.preview?.name ?: "link",
                ClientRunState.STOPPED, 4, 0, 0, 0, request.directory ?: "/d")
        }
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) {
            levels.getOrPut(hash) { HashMap() } += priorities
        }
        override suspend fun setStarted(hash: String, started: Boolean) = fail("never started")
        override suspend fun remove(hash: String, deleteData: Boolean) = fail("never removed")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = fail("never moved")
        override suspend fun recheck(hash: String) = fail("never rechecked")
    }

    private fun plan() = runBlocking { ClientBackupPlan.read(archive, ClientOperations(client, 2, 1)) }
    private fun restore(plan: ClientBackupPlan, chosen: List<String>, directory: String = "/d", current: () -> Boolean = { true }) =
        mutableListOf<ClientBatchResult>().also { lines -> runBlocking {
            restoreBackupTo(receipts, ClientOperations(client, 2, 1), me, plan, chosen, directory,
                { hash, alias -> names += hash to alias; true }, current) { lines += it }
        } }

    @Test fun restoreProjectionBoundsOnlyPayloadAndKeepsOriginalFileIndices() {
        val padded = listOf(
            TorrentMetainfoFile("pack/a", 8, false),
            TorrentMetainfoFile("pack/.pad/16", 16, true),
            TorrentMetainfoFile("pack/b", 4, false)
        )
        val preview = TorrentMetainfoPreview("pack", "a".repeat(40), padded.size, 28, 16_384, files = padded)
        assertEquals(listOf(0, 2), AddFileChoices.declared(preview, maxPayloadFiles = 2)?.map { it.index })
        assertEquals(null, AddFileChoices.declared(preview, maxPayloadFiles = 1))
        assertEquals(listOf("pack/a", "pack/b"), AddFileChoices.declared(preview)?.map { it.path })
    }

    @Test fun onlyMissingDefinitionsAreAddedStoppedWithTheirChoicesAndName() {
        val there = hashes.getValue("two")
        client.jobs[there] = ClientTorrent(there.uppercase(), "two", ClientRunState.SEEDING, 4, 4, 0, 0, "/d")
        val plan = plan()
        assertEquals(1, plan.present)
        assertEquals(setOf("one", "three"), plan.missing.map { it.second }.toSet())
        val lines = restore(plan, listOf(hashes.getValue("one"), hashes.getValue("three")))
        assertEquals(listOf("Added stopped with its file choices", "Added stopped"), lines.map { it.text })
        assertTrue(client.adds.all { !it.startNow && it.directory == null })
        assertEquals(mapOf(0 to ClientFilePriority.SKIP, 1 to ClientFilePriority.HIGH), client.levels[hashes.getValue("one")])
        assertEquals(listOf(hashes.getValue("one") to "Named one"), names)
        assertFalse(receipts.blocksWrite(ProtocolOperationReceiptOwner.Key(me, hashes.getValue("one"))))
        assertTrue(plan().missing.isEmpty())
    }

    @Test fun anotherFolderIsSentAndAnUnconfirmedAddStopsWithoutARepeat() {
        client.onAdd = { hash -> if (hash == hashes.getValue("two")) throw ClientWriteUncertainException("lost") }
        val lines = restore(plan(), listOf("one", "two", "three").map(hashes::getValue), "/other")
        assertEquals(listOf(true, false), lines.map { it.done })
        assertTrue(lines.last().stopped)
        assertEquals(listOf("/other", "/other"), client.adds.map { it.directory })
        assertTrue(receipts.blocksWrite(ProtocolOperationReceiptOwner.Key(me, hashes.getValue("two"))))
        assertTrue("an unsettled request is not sent again", restore(plan(), listOf(hashes.getValue("two"))).single().stopped)
        assertEquals(2, client.adds.size)
    }

    @Test fun aSavedMagnetIsAddedStoppedFromItsExactLinkOnly() {
        val (plain, odd) = "1".repeat(40) to "2".repeat(40)
        fun link(hash: String, more: String) = "magnet:?xt=urn:btih:$hash&dn=link$more"
        val saved = SnapshotManifestV1.decode(SnapshotManifestV1.encode(SnapshotManifestV1.Manifest("chunks-android",
            "2026-12-24T00:00:00Z", SnapshotManifestV1.Source.LOCAL, listOf(
                SnapshotManifestV1.Item(plain, "link", SnapshotManifestV1.Recovery.MAGNET, link(plain, "&tr=http%3A%2F%2Ft.example%2Fa"),
                    settings = SnapshotManifestV1.Settings("Named link")),
                SnapshotManifestV1.Item(odd, "odd", SnapshotManifestV1.Recovery.MAGNET, link(odd, "&x.pe=10.0.0.1%3A6881")))), emptyMap()))
        fun read() = runBlocking { ClientBackupPlan.read(saved, ClientOperations(client, 2, 1)) }
        client.missing += ClientCapability.ADD_MAGNET
        assertEquals(2, read().unsupportedMagnets)
        assertTrue(read().missing.isEmpty())
        client.missing -= ClientCapability.ADD_MAGNET
        val plan = read()
        assertEquals(setOf(plain, odd), plan.missing.map { it.first }.toSet())
        val lines = restore(plan, listOf(odd, plain))
        assertEquals(listOf("Not changed. Review its magnet in Add instead",
            "Added stopped as a magnet. It has no file list until you start it"), lines.map { it.text })
        assertEquals(link(plain, "&tr=http%3A%2F%2Ft.example%2Fa"), (client.adds.single().source as ClientAddSource.Magnet).uri)
        assertFalse(client.adds.single().startNow)
        assertEquals(listOf(plain to "Named link"), names)
        assertEquals(1, read().present)
    }

    @Test fun aChangedConnectionSendsNothing() {
        val lines = restore(plan(), listOf("one", "three").map(hashes::getValue), current = { false })
        assertTrue(lines.single().stopped)
        assertTrue(client.adds.isEmpty())
    }

    @Test fun aJobAddedSinceTheReviewIsLeftAlone() {
        val plan = plan()
        val hash = hashes.getValue("three")
        client.jobs[hash] = ClientTorrent(hash, "three", ClientRunState.SEEDING, 4, 4, 0, 0, "/elsewhere")
        assertEquals("Not changed. Already in this client", restore(plan, listOf(hash)).single().text)
        assertTrue(client.adds.isEmpty())
    }

    @Test fun nothingIsSentBeforeTheReviewIsConfirmed() {
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                dispatchResult(requestCode, Uri.parse("content://backup/one"))
            }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        rule.setContent { CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ClientBackupRestorePanel("Studio", { true }, { plan() }) { plan, chosen, directory, onResult ->
                    restoreBackupTo(receipts, ClientOperations(client, 2, 1), me, plan, chosen, directory, { _, _ -> true }, { true }, onResult = onResult)
                }
            }
        } }
        rule.onNodeWithText("Choose a snapshot to restore from").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("3 missing on Studio · 0 already there").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Review restore of 0…").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("one · ${hashes.getValue("one")}").performScrollTo().performClick()
        rule.onNodeWithText("Review restore of 1…").performScrollTo().performClick()
        assertTrue(client.adds.isEmpty())
        rule.onNodeWithText("Restore stopped").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("1 of 1 restored to Studio.").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(hashes.getValue("one")), client.adds.map { it.source.infoHash })
    }

    @Test fun aSnapshotChosenBeforeConnectingIsComparedWithoutAPicker() {
        rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) {
            ClientBackupRestorePanel("Bigly", { true }, { error("no picker here") }, given = { plan() }) { plan, chosen, directory, onResult ->
                restoreBackupTo(receipts, ClientOperations(client, 2, 1), me, plan, chosen, directory, { _, _ -> true }, { true }, onResult = onResult)
            }
        } }
        rule.onNodeWithText("Choose a snapshot to restore from").assertDoesNotExist()
        rule.onNodeWithText("Compare the snapshot with Bigly").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("3 missing on Bigly · 0 already there").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(client.adds.isEmpty())
    }

    @Test fun fullDefinitionsUseTheirCompleteIdentityAndOwnReceipt() {
        val shared = listOf(true, false).map { v2Only ->
            io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.buildForShare(io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request(
                if (v2Only) "pure" else "both", listOf("a.bin", "b.bin").map { file ->
                    io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(listOf(file), 20_000) { ByteArray(20_000) { it.toByte() }.inputStream() }
                }, pieceLength = 16 * 1024, hybrid = !v2Only), v2Only).torrent
        }
        val rows = shared.map { bytes ->
            val identity = TorrentMetainfoReader.inspectV2(bytes).identity
            SnapshotManifestV1.Bep52Inventory(identity, if (identity.v1 == null) "pure" else "both", hasDefinition = true,
                displayAlias = "Named both".takeIf { identity.v1 != null },
                filePriorities = listOf(SnapshotFilePriorities.Level.SKIP, SnapshotFilePriorities.Level.HIGH))
        }
        val (pure, both) = rows
        val full = SnapshotManifestV1.decode(SnapshotManifestV1.encode(SnapshotManifestV1.Manifest("chunks-android",
            "2026-12-24T00:00:00Z", SnapshotManifestV1.Source.QBITTORRENT, emptyList(), rows.sortedBy { it.identity.v2 }),
            rows.zip(shared).associate { (row, bytes) -> requireNotNull(row.identity.v2) to bytes }))
        val sent = mutableListOf<String>()
        val port = object : FullBackupPort {
            override fun accepts(version: String?) = version == "5"
            override suspend fun add(row: SnapshotManifestV1.Bep52Inventory, definition: ByteArray, folder: String, beforeWrite: () -> Unit): ClientOperationOutcome {
                beforeWrite()
                sent += "${row.originalName} $folder"
                return ClientOperationOutcome.Verified(requireNotNull(row.identity.v2),
                    ClientTorrent(requireNotNull(row.identity.v2).take(40), row.originalName, ClientRunState.STOPPED, 40_000, 0, 0, 0, folder))
            }
            override suspend fun choose(job: ClientTorrent, saved: SnapshotAddChoices) = job.name == "pure"
        }
        fun read(port: FullBackupPort?) = runBlocking { ClientBackupPlan.read(full, ClientOperations(client, 2, 1), port) }
        assertEquals("this client cannot take them", 2, read(null).unsupported)
        val plan = read(port)
        assertEquals(setOf(pure, both).map { it.identity.storedIdentity() }.toSet(), plan.missing.map { it.first }.toSet())
        val lines = mutableListOf<ClientBatchResult>()
        fun run(vararg keys: String) = runBlocking { restoreBackupTo(receipts, ClientOperations(client, 2, 1), me, plan, keys.toList(), "/other",
            { key, alias -> names += key to alias; true }, { true }, port) { lines += it } }
        run(pure.identity.storedIdentity(), both.identity.storedIdentity())
        assertEquals(listOf("Added stopped with its file choices",
            "Added stopped. Its file choices were not restored. Check them before starting it"), lines.map { it.text })
        assertEquals(listOf("pure /other", "both /other"), sent)
        assertEquals(listOf(both.identity.storedIdentity() to "Named both"), names)
        assertFalse(receipts.blocksWrite(ProtocolOperationReceiptOwner.Key(me, pure.identity.storedIdentity())))
        // A hybrid already registered under its v1 hash is present.
        val v1 = requireNotNull(both.identity.v1)
        client.jobs[v1] = ClientTorrent(v1, "both", ClientRunState.STOPPED, 4, 0, 0, 0, "/d")
        assertEquals(listOf(pure.identity.storedIdentity()), read(port).missing.map { it.first })

        // A complete reported identity is also sufficient to withhold another Add.
        val reported = QBittorrentReportedIdentity(requireNotNull(pure.identity.v2).take(40), pure.identity, 1L, "/d")
        val locator = "a".repeat(40)
        client.jobs[locator] = ClientTorrent(locator, "pure", ClientRunState.STOPPED, 4, 0, 0, 0, "/d",
            reportedBep52 = reported)
        assertEquals(2, read(port).present)
        assertTrue(read(port).missing.isEmpty())
    }
}
