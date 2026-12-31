package io.github.gamesbyian.chunks

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import java.io.File
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemotePathMappingAndroidTest {
    @get:Rule val temp = TemporaryFolder()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Before fun clean() { context.getSharedPreferences(RemotePathRuleStore.PREFS, 0).edit().clear().commit() }

    @Test fun theAndroidFolderAdapterReadsAProviderShareOnlyWithAKeptGrant() = runBlocking {
        val share = temp.newFolder("share")
        val files = linkedMapOf("a.bin" to ByteArray(50_000).also(Random(3)::nextBytes), "b.bin" to ByteArray(20_001).also(Random(4)::nextBytes))
        files.forEach { (n, b) -> File(share, "tv/Show/$n").apply { parentFile!!.mkdirs() }.writeBytes(b) }
        val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Show",
            files.map { (n, b) -> TorrentMetainfoBuilder.Entry(listOf(n), b.size.toLong()) { b.inputStream() } }, pieceLength = 16 * 1024))
        val tree = TestTreeProvider.install(share, reorderColumns = true)
        val torrent = ClientTorrent(fx.infoHashV1, "Show", ClientRunState.SEEDING, fx.totalBytes, fx.totalBytes, 0, 0, "/downloads/tv")
        val saf = SafMappedTree(context, tree)

        assertNull("no kept grant, no folder", saf.root())
        assertEquals(MappingCheck.Reason.FOLDER_UNAVAILABLE,
            (RemotePathMapper.check("/downloads", saf, torrent, fx.torrent) as MappingCheck.Refused).reason)

        context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val tv = saf.children(saf.root()!!, 1).nodes.single()
        val show = saf.children(tv, 1).nodes.single()
        val truncated = saf.children(show, 1)
        assertEquals(1, truncated.rows)
        assertTrue(truncated.truncated)
        val exact = saf.children(show, 2)
        assertEquals(2, exact.rows)
        assertFalse(exact.truncated)

        val check = RemotePathMapper.check("/downloads", saf, torrent, fx.torrent)
        assertTrue(check.toString(), check is MappingCheck.Verified)
        check as MappingCheck.Verified
        assertEquals(listOf("Show/a.bin", "Show/b.bin"), check.files.map { it.path })
        assertTrue(check.files.all { it.node.uri.startsWith("content://${TestTreeProvider.AUTHORITY}/tree/") })
        assertEquals(50_000L, check.files[0].node.size)

        context.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertEquals("a removed grant fails closed", MappingCheck.Reason.FOLDER_UNAVAILABLE,
            (RemotePathMapper.check("/downloads", saf, torrent, fx.torrent) as MappingCheck.Refused).reason)
    }

    @Test fun providerCancellationSignalsTheOpenButHoldsCapacityUntilItReturns() = runBlocking {
        val lane = ProviderReadLane(1)
        val entered = CountDownLatch(1)
        val signalled = CountDownLatch(1)
        val release = CountDownLatch(1)
        val operation = async {
            lane.execute { read ->
                read.documentSignal().setOnCancelListener { signalled.countDown() }
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                "late reply"
            }
        }
        try {
            withContext(Dispatchers.IO) { assertTrue(entered.await(5, TimeUnit.SECONDS)) }
            operation.cancelAndJoin()
            withContext(Dispatchers.IO) { assertTrue(signalled.await(5, TimeUnit.SECONDS)) }
            assertNull(lane.execute { "unexpected call" })
        } finally {
            release.countDown()
        }
        withTimeout(5_000) {
            while (lane.execute { Unit } == null) delay(1)
        }
        assertTrue(operation.isCancelled)
    }

    @Test fun rulesArePerClientNeverOverlapAndADamagedRecordMapsNothing() {
        val store = RemotePathRuleStore(context)
        fun rule(root: String, tree: String = "content://t/tree/x") = RemotePathRule(root, tree, RemotePathRule.Proof("a".repeat(40), 4, 2, 1))
        assertTrue(store.add("client-a", rule("/data")))
        assertFalse("a root inside a saved root would disagree with it", store.add("client-a", rule("/data/tv")))
        assertFalse("and so would its parent", store.add("client-a", rule("/")))
        assertTrue("a prefix of a name is another folder", store.add("client-a", rule("/database")))
        assertTrue("another client's names are its own", store.add("client-b", rule("/data", "content://t/tree/y")))
        assertEquals(listOf("/data", "/database"), (store.read("client-a") as RemotePathRuleStore.Read.Rules).rules.map { it.remoteRoot })
        assertEquals(rule("/data"), (RemotePathRuleStore(context).read("client-a") as RemotePathRuleStore.Read.Rules).rules[0])
        assertTrue(store.treeInUse("content://t/tree/y"))
        assertTrue(store.remove("client-b", "/data"))
        assertFalse(store.treeInUse("content://t/tree/y"))

        val prefs = context.getSharedPreferences(RemotePathRuleStore.PREFS, 0)
        val key = prefs.all.entries.single { (it.value as String).contains("/database") }.key
        prefs.edit().putString(key, "[{\"root\":\"/a/../etc\",\"tree\":\"t\",\"hash\":\"h\",\"pieces\":1,\"files\":1,\"at\":0}]").commit()
        assertEquals(RemotePathRuleStore.Read.Unreadable, store.read("client-a"))
        assertFalse("nothing is added to a damaged record", store.add("client-a", rule("/x")))
        prefs.edit().putString(key, "{not json").commit()
        assertEquals(RemotePathRuleStore.Read.Unreadable, store.read("client-a"))
        assertTrue(store.remove("client-a", ""))
        assertEquals(RemotePathRuleStore.Read.Rules(emptyList()), store.read("client-a"))
    }
}
