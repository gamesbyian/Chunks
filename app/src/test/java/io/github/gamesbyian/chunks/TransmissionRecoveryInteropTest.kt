package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.storage.SftpDelivery
import io.github.gamesbyian.chunks.storage.SftpReadPlace
import io.github.gamesbyian.chunks.storage.SftpReadTree
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** An opt-in authenticated loopback daemon and the existing pinned OpenSSH fixture. */
class TransmissionRecoveryInteropTest {
    @Test fun reattachesRelocatedFolderAndSeeds() = recover(Layout.INTACT, start = true)
    @Test fun restoresRenamedFileWithoutMovingOriginal() = recover(Layout.RENAMED)
    @Test fun restoresScatteredFiles() = recover(Layout.SCATTERED)
    @Test fun partialCopiesStayStopped() = recover(Layout.PARTIAL)
    @Test fun rejectsWrongContent() = recover(Layout.WRONG)
    @Test fun routeRevocationAfterRebindPreventsStart() = recover(Layout.INTACT, start = true, revoke = true)
    @Test fun stopWaitingLetsTheNativeCheckFinishWithoutStarting() = recover(Layout.INTACT, start = true, stopWaiting = true)

    private enum class Layout { INTACT, RENAMED, SCATTERED, PARTIAL, WRONG }

    private fun recover(layout: Layout, start: Boolean = false, revoke: Boolean = false, stopWaiting: Boolean = false) = runBlocking {
        fun env(name: String) = System.getenv("CHUNKS_RECOVERY_FIXTURE_$name").orEmpty()
        val url = env("TRANSMISSION_URL")
        assumeTrue(url.startsWith("http://127.0.0.1:") && env("ROOT").isNotBlank() && env("SSH_KEY").isNotBlank())
        val root = Files.createTempDirectory(File(env("ROOT")).toPath(), "transmission-recovery-").toFile()
        val old = File(root, "old").apply { mkdir() }
        val name = "transmission-recovery-${System.nanoTime()}"
        val files = linkedMapOf("a.bin" to Random(11).nextBytes(65_536), "nested/b.bin" to Random(22).nextBytes(190_103))
        val made = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            files.map { (path, bytes) -> TorrentMetainfoBuilder.Entry(path.split('/'), bytes.size.toLong()) { bytes.inputStream() } },
            trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024, private = true))
        val hash = made.infoHashV1
        val client = TransmissionClient(RemoteCredentials(url, env("TRANSMISSION_USER"), env("TRANSMISSION_PASS")))
        val sources = linkedMapOf<String, File>()
        for ((path, bytes) in files) {
            if (layout == Layout.PARTIAL && path != "a.bin") continue
            val candidate = when (layout) {
                Layout.INTACT, Layout.WRONG -> "found/$name/$path"
                Layout.RENAMED -> if (path == "a.bin") "found/$name/another.bin" else "found/$name/$path"
                Layout.PARTIAL, Layout.SCATTERED -> "elsewhere/${sources.size}/another.bin"
            }
            sources[path] = File(root, candidate).apply {
                parentFile!!.mkdirs()
                writeBytes(if (layout == Layout.WRONG) ByteArray(bytes.size) else bytes)
            }
        }
        var allowed = true
        val place = requireNotNull(SftpReadPlace.of("127.0.0.1:${env("SSH_PORT")}", env("SSH_USER"), env("SSH_PIN"), root.path))
        val tree = SftpReadTree(place, SftpDelivery.Route { _, _, _ -> null }, { allowed },
            SftpDelivery.Login { ssh, user -> ssh.authPublickey(user, env("SSH_KEY")) }, strict = true)
        try {
            withContext(RemoteWriteOwnerFence { true }) {
                client.add(ClientAddRequest(ClientAddSource.TorrentFile(made.torrent), old.path, startNow = false))
            }
            val before = withTimeout(5_000) {
                var state = requireNotNull(client.recoveryState(hash))
                while (state.status != 0L) {
                    delay(30)
                    state = requireNotNull(client.recoveryState(hash))
                }
                state
            }
            val binding = TransmissionRecoveryBinding(client, hash, old.path) { made.torrent }
            val recovery = RemoteMovedFileRecovery(binding, hash, name, made.totalBytes, root.path, tree) { allowed }
            val search = recovery.search()
            if (layout == Layout.WRONG) {
                assertTrue(search.plans.isEmpty())
                assertEquals(before, client.recoveryState(hash))
                return@runBlocking
            }
            assertEquals(search.message, 1, search.plans.size)
            val plan = search.plans.single()
            if (stopWaiting) {
                val observation = async {
                    recovery.restore(plan, start = true) { step ->
                        if (step == "Verification: Files are being checked on the client") cancel()
                    }
                }
                assertTrue(runCatching { observation.await() }.exceptionOrNull() is CancellationException)
                val after = withTimeout(5_000) {
                    var state = requireNotNull(client.recoveryState(hash))
                    while (state.status == 1L || state.status == 2L) {
                        delay(30)
                        state = requireNotNull(client.recoveryState(hash))
                    }
                    state
                }
                assertEquals(before.copy(directory = File(plan.folder).parentFile!!.path), after)
                val map = requireNotNull(client.readPieceMap(hash,
                    io.github.gamesbyian.chunks.rpc.TransmissionPieceStates.VERSION))
                assertEquals(plan.pieces, map.ranges.sumOf { it.downloaded })
                assertFalse(File(old, name).exists())
                return@runBlocking
            }
            val restored = recovery.restore(plan, start) { step ->
                if (revoke && step.startsWith("Waiting for Transmission")) allowed = false
            }
            val after = requireNotNull(client.recoveryState(hash))
            assertEquals(before.copy(directory = File(plan.folder).parentFile!!.path, status = after.status), after)
            if (revoke) {
                assertFalse(restored.complete)
                assertEquals(0L, after.status)
                return@runBlocking
            }
            if (layout == Layout.PARTIAL) {
                assertTrue(restored.message, restored.message.startsWith("Partial restore kept stopped"))
                assertEquals(listOf("nested/b.bin"), plan.missingFiles)
                assertFalse(File(plan.folder, "nested/b.bin").exists())
            } else assertTrue(restored.message, restored.complete)
            assertEquals(if (start) 6L else 0L, after.status)
            for ((path, source) in sources) {
                assertArrayEquals(files.getValue(path), source.readBytes())
                assertArrayEquals(files.getValue(path), File(plan.folder, path).readBytes())
            }
            assertFalse(File(old, name).exists())
        } finally {
            tree.close()
            withContext(RemoteWriteOwnerFence { true }) { runCatching { client.remove(hash, deleteData = false) } }
            root.deleteRecursively()
        }
    }
}
