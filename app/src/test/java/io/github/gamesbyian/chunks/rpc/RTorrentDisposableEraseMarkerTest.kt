package io.github.gamesbyian.chunks.rpc

import java.io.File
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * A real erase hook on the disposable loopback rTorrent that deletes the files of a job marked in custom5, as
 * erasedata's does. Keep-files removal must refuse while the mark is set, and must keep every byte once it is clear.
 */
class RTorrentDisposableEraseMarkerTest {
    private fun remote(): Pair<RTorrentRemote, File> {
        val address = System.getenv("CHUNKS_DISPOSABLE_RT_URL").orEmpty()
        assumeTrue("Runs only inside the disposable rTorrent rig", address.isNotBlank())
        val uri = URI(address)
        require(uri.scheme == "http" && uri.host == "127.0.0.1" && uri.port == 18080 &&
            uri.path == "/RPC2" && uri.rawQuery == null && uri.userInfo == null) {
            "Refusing to mutate outside the disposable loopback rig"
        }
        val target = File(System.getenv("CHUNKS_DISPOSABLE_TARGET_DIR").orEmpty())
        require(target.isAbsolute && target.path.contains("chunks-data") && target.isDirectory)
        return RTorrentRemote(RemoteCredentials(address, "", "")) to target
    }

    private class Job(val hash: String, val file: File, val payload: ByteArray)

    private suspend fun add(rtorrent: RTorrentRemote, root: File, name: String): Job {
        val payload = name.toByteArray()
        val file = File(root, name).apply { writeBytes(payload) }
        val piece = java.security.MessageDigest.getInstance("SHA-1").digest(payload)
        val metainfo = "d8:announce27:http://127.0.0.1:9/announce4:infod6:lengthi${payload.size}e4:name${name.length}:${name}12:piece lengthi16384e6:pieces20:"
            .toByteArray(Charsets.ISO_8859_1) + piece + "ee".toByteArray()
        rtorrent.loadStoppedTorrentBytes(metainfo, root.absolutePath)
        val hash = TorrentMetainfoReader.preview(metainfo).infoHashV1
        repeat(30) { if (rtorrent.listTransfers("main").none { it.hash.equals(hash, true) }) Thread.sleep(300) }
        return Job(hash, file, payload)
    }

    @Test fun aMarkedJobIsRefusedAndAClearedOneKeepsItsFiles() = runBlocking {
        val (rtorrent, root) = remote()
        val stamp = System.nanoTime()
        val hook = "chunks_marker_$stamp"
        val jobs = listOf("marked", "bystander", "control").map { add(rtorrent, root, "$it-$stamp.bin") }
        val (selected, bystander, control) = jobs
        rtorrent.call("method.set_key", listOf("", "event.download.erased", hook,
            "branch=d.custom5=,\"execute={rm,-f,--,(cat,(d.directory),/,(d.name))}\""))
        try {
            suspend fun erase(job: Job): SessionEraseOutcome {
                val row = rtorrent.listTransfers("main").single { it.hash.equals(job.hash, true) }
                return rtorrent.eraseFromSession(row.hash, row.name, row.directory)
            }
            rtorrent.call("d.custom5.set", listOf(selected.hash, "1"))
            val refused = runCatching { erase(selected) }.exceptionOrNull()
            assertTrue("$refused", refused is ClientRefusedException)
            assertEquals(jobs.size, rtorrent.listTransfers("main").count { row -> jobs.any { it.hash.equals(row.hash, true) } })
            jobs.forEach { assertArrayEquals(it.payload, it.file.readBytes()) }

            rtorrent.call("d.custom5.set", listOf(selected.hash, ""))
            assertTrue(erase(selected) is SessionEraseOutcome.VerifiedRemoved)
            Thread.sleep(500)
            assertArrayEquals("Kept files stay byte for byte", selected.payload, selected.file.readBytes())

            // The hook is real: the same erase on a job that is still marked does delete its file.
            rtorrent.call("d.custom5.set", listOf(control.hash, "1"))
            rtorrent.call("d.erase", listOf(control.hash))
            repeat(20) { if (control.file.exists()) Thread.sleep(200) }
            assertTrue("The control hook deleted the marked job's file", !control.file.exists())
            assertArrayEquals(bystander.payload, bystander.file.readBytes())
            assertTrue(rtorrent.listTransfers("main").any { it.hash.equals(bystander.hash, true) })

            // Without the hook, the same mark is only a label and must not stop a keep-files removal.
            rtorrent.call("method.set_key", listOf("", "event.download.erased", hook))
            rtorrent.call("d.custom5.set", listOf(bystander.hash, "label"))
            assertTrue(erase(bystander) is SessionEraseOutcome.VerifiedRemoved)
            Thread.sleep(500)
            assertArrayEquals(bystander.payload, bystander.file.readBytes())
        } finally {
            rtorrent.call("method.set_key", listOf("", "event.download.erased", hook))
            runCatching { rtorrent.call("d.erase", listOf(bystander.hash)) }
            jobs.forEach { it.file.delete() }
        }
    }
}
