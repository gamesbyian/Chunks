package io.github.gamesbyian.chunks.interop

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.ProtocolOperationReceipts
import io.github.gamesbyian.chunks.model.LifecycleReply
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.typedLifecycleAdapter
import java.net.URL
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class Aria2ListLifecycleInteropTest {
    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_$name").orEmpty()

    @Test fun theListStartsAndStopsOneRealAria2JobThroughTheSharedReceipts() = runBlocking {
        val url = env("ARIA2_URL")
        val secret = env("ARIA2_SECRET")
        assumeTrue("A real aria2 is not configured", url.isNotEmpty())
        fun call(method: String, vararg params: Any): Any {
            val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method)
                .put("params", JSONArray().put("token:$secret").also { list -> params.forEach(list::put) })
            val connection = URL(url).openConnection() as java.net.HttpURLConnection
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toString().encodeToByteArray()) }
            return JSONObject(connection.inputStream.readBytes().decodeToString()).get("result")
        }
        val name = "chunks-aria-" + System.nanoTime()
        val torrent = ("d8:announce20:http://127.0.0.1:1/a4:infod6:lengthi1048576e4:name" + name.length + ":" + name +
            "12:piece lengthi1048576e6:pieces20:" + "a".repeat(20) + "ee").encodeToByteArray()
        call("aria2.addTorrent", Base64.getEncoder().encodeToString(torrent), JSONArray(),
            JSONObject().put("pause", "true").put("bt-remove-unselected-file", "false"))
        ProtocolOperationReceipts.install(ApplicationProvider.getApplicationContext<Context>())
        val rpc = Aria2Rpc(url, secret)
        suspend fun step(start: Boolean): LifecycleReply {
            val read = rpc.inspectForLifecycle()
            val job = read.snapshot.torrents.single { it.name == name }
            val row = UnifiedTransferObservation(
                io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(
                    io.github.gamesbyian.chunks.model.EnvironmentId("a".repeat(64)), job.infoHash),
                name, name, null, null, !start, null, null, null)
            return typedLifecycleAdapter("a".repeat(64), listOf(row), ProtocolOperationReceipts.owner,
                { read.operations(job.infoHash) }) { true }.setStarted(job.infoHash, start)
        }
        assertEquals(LifecycleReply.VERIFIED, step(true))
        assertEquals(LifecycleReply.VERIFIED, step(false))
        val read = rpc.inspectForLifecycle()
        val job = read.snapshot.torrents.single { it.name == name }
        val environment = io.github.gamesbyian.chunks.model.EnvironmentId("a".repeat(64))
        val listed = UnifiedTransferObservation(
            io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(environment, job.infoHash),
            name, name, null, null, false, null, null, null)
        val lines = io.github.gamesbyian.chunks.removeSelectedJobs(ApplicationProvider.getApplicationContext<Context>(),
            listOf(listed), mapOf(environment to io.github.gamesbyian.chunks.TypedRemoveTarget("aria2",
                { read.operations(it) }) { true })) { true }
        assertEquals("$lines", listOf("$name: Removed from aria2; files kept."), lines)
        assertEquals(emptyList<String>(), rpc.inspectForLifecycle().snapshot.torrents.map { it.name }.filter { it == name })
        Unit
    }
}
