package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.ResumeHostOsShadow
import io.github.gamesbyian.chunks.engine.seedingIdentity
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavLoopback
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O094/O116: the real Local engine, runner and saved record delivering to a REAL WebDAV server
 * (tools/interop/start_webdav_fixture.py). */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
class LocalWebDavFolderDeliveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val app: Context get() = ApplicationProvider.getApplicationContext()
    private val root = System.getenv("CHUNKS_WEBDAV_LOCAL_ROOT").orEmpty()
    private val password = System.getenv("CHUNKS_WEBDAV_KEY").orEmpty()
    private var engine: LocalTorrentEngine? = null
    private val transport = WebDavLoopback()
    private val holder = LocalEngineHolder::class.java.getDeclaredField("engine").apply { isAccessible = true }

    private class Keys : SealingKeys {
        private val secret: SecretKey = SecretKeySpec(ByteArray(32) { (it * 7 + 13).toByte() }, "AES")
        override fun encryptionKey() = secret
        override fun decryptionKey(): SecretKey? = secret
        override fun erase() = Unit
    }

    @Before fun start() {
        assumeTrue("Only with the disposable WebDAV process", root.isNotEmpty() && password.isNotEmpty())
        DesktopLibtorrent.ensureLoaded()
        LocalFolderDeliveries.restart()
        LocalFolderDeliveries.keys = Keys()
        val pin = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        LocalFolderDeliveries.dav = { WebDavDelivery({ listOf(pin) }, transport) }
        engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state")))
            .also { it.start(); holder.set(null, it) }
    }

    @After fun stop() {
        LocalFolderDeliveries.rules.keys.toList().forEach { LocalFolderDeliveries.forget(app, it) }
        LocalFolderDeliveries.dav = { WebDavDelivery() }
        LocalFolderDeliveries.restart()
        holder.set(null, null)
        engine?.close()
    }

    private fun bytes(seed: Int, size: Int) = ByteArray(size).also { Random(seed).nextBytes(it) }
    private val main = "one (final) é.mkv"
    private val sub = "Sub & titles (é)/en #1 100%.srt"

    private fun add(label: String): LocalTransferStatus {
        val save = temp.newFolder(label)
        File(save, "Show/$sub").parentFile!!.mkdirs()
        File(save, "Show/$main").writeBytes(bytes(1, 300_000))
        File(save, "Show/$sub").writeBytes(bytes(2, 9_000))
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Show", listOf(
            TorrentMetainfoBuilder.Entry(listOf(main), 300_000) { bytes(1, 300_000).inputStream() },
            TorrentMetainfoBuilder.Entry(sub.split('/'), 9_000) { bytes(2, 9_000).inputStream() }), pieceLength = 16384)).torrent
        val row = (engine!!.addStoppedChecked(torrent, save) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, engine!!.recheckRegistration(row).outcome)
        return row
    }

    private fun rule(row: LocalTransferStatus, folder: String) = LocalFolderDeliveries.Rule(
        requireNotNull(row.seedingIdentity()), row.infoHash, row.addedAtEpochMillis,
        LocalFolderDeliveries.DavRoute("https://dav.interop.example/collection/", "fixture").encode(),
        folder, unmetered = false, charging = false)

    private fun observeUntil(owner: String, wanted: LocalFolderDeliveries.Phase) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (LocalFolderDeliveries.rules[owner]?.phase != wanted) {
            check(System.nanoTime() < deadline) { "${LocalFolderDeliveries.rules[owner]} ${transport.verbs}" }
            LocalFolderDeliveryRunner.observe(app, engine!!, engine!!.list()) { true }
            Thread.sleep(50)
        }
    }

    private fun assertDelivered(folder: File) {
        assertArrayEquals(bytes(1, 300_000), File(folder, main).readBytes())
        assertArrayEquals(bytes(2, 9_000), File(folder, sub).readBytes())
        assertEquals("nothing else is left there", 3, folder.walk().drop(1).count())
    }

    @Test fun anInterruptedDeliveryIsSentAgainReadBackAndCanBeUpdated() {
        val disk = File(root)
        val name = "Am\u00e9lie & (show) " + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
        val rule = rule(add("one"), name)
        transport.cutUploadAfter = 100_000
        assertTrue(LocalFolderDeliveries.confirm(app, rule, password, keepPassword = true))
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.RETRY)
        val unfinished = File(disk, name).listFiles().orEmpty().single()
        assertTrue(unfinished.name, unfinished.name.endsWith(".partial") && unfinished.length() == 100_000L)
        // The process ended in between.
        LocalFolderDeliveries.restart()
        LocalFolderDeliveries.load(app)
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.DONE)
        assertDelivered(File(disk, name))
        assertTrue(app.getSharedPreferences("folder_delivery_sign_in", Context.MODE_PRIVATE).all.isEmpty())
        val record = File(app.noBackupFilesDir, "folder-deliveries").listFiles().orEmpty().joinToString { it.readText() }
        assertFalse(record, password in record)

        // A file removed on the server is sent again; the rest is only read.
        assertTrue(File(disk, "$name/$sub").delete())
        transport.verbs.clear()
        assertTrue(LocalFolderDeliveries.update(app, rule.owner, password, keepPassword = false))
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.DONE)
        assertDelivered(File(disk, name))
        assertEquals(1, transport.verbs.count { it == "PUT" })
        assertFalse("DELETE" in transport.verbs)

        // A changed file there is never replaced.
        File(disk, "$name/$main").writeBytes(bytes(3, 300_000))
        assertTrue(LocalFolderDeliveries.update(app, rule.owner, password, keepPassword = false))
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.REVIEW)
        assertArrayEquals(bytes(3, 300_000), File(disk, "$name/$main").readBytes())
        File(disk, name).deleteRecursively()
        println("CHUNKS_WEBDAV_FOLDER: interrupted=true delivered=true updated=true replaced=false")
    }

    @Test fun aTakenFolderAndARefusedSignInChangeNothing() {
        val name = "taken " + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
        val taken = File(root, name).apply { mkdirs() }
        File(taken, "mine.txt").writeText("keep")
        val rule = rule(add("two"), name)
        assertTrue(LocalFolderDeliveries.confirm(app, rule, password, keepPassword = false))
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.REVIEW)
        assertEquals(listOf("mine.txt"), taken.list()!!.toList())
        assertEquals("keep", File(taken, "mine.txt").readText())
        assertFalse(transport.verbs.any { it == "PUT" || it == "DELETE" || it == "MOVE" || it == "MKCOL" })
        taken.deleteRecursively()
        LocalFolderDeliveries.again(app, rule.owner)
        LocalFolderDeliveries.restart()
        LocalFolderDeliveries.load(app)
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.SIGN_IN)
        assertTrue(LocalFolderDeliveries.signIn(app, rule.owner, "not the password"))
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.SIGN_IN)
        assertFalse(taken.exists())
    }
}
