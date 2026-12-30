package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.ServiceRequestNotSent
import io.github.gamesbyian.chunks.ServiceHttp
import io.github.gamesbyian.chunks.media.MediaManagerImport.CommandState
import io.github.gamesbyian.chunks.media.MediaManagerImport.Outcome
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Only disposable Sonarr and Radarr with fresh /tmp/chunks-<run>/{ok,lost} fixture directories. */
class MediaManagerImportInteropTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun exactCopyScanAndLostReplyRecoveryAcrossStoreReopen() = runBlocking {
        val run = System.getenv("CHUNKS_SCAN_FIXTURE").orEmpty()
        assumeTrue("Requires both loopback managers", run.matches(Regex("[a-f0-9]{16}")))
        val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(3)).build()
        for (kind in MediaManagerKind.entries) {
            val port = if (kind == MediaManagerKind.SONARR) 13977 else 13978
            val key = requireNotNull(System.getenv("CHUNKS_${kind.name}_FIXTURE_KEY"))
            val base = "https://manager.example"
            val dir = temp.newFolder(kind.name)
            val root = "/tmp/chunks-$run"
            val sent = mutableListOf<String>()
            val transport = object : ServiceHttp {
                private fun call(uri: URI, headers: Map<String, String>, body: ByteArray?): Pair<Int, ByteArray> {
                    require(uri.toString().startsWith("$base/api/v3/"))
                    val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port" + uri.rawPath))
                        .timeout(Duration.ofSeconds(8))
                    headers.forEach { (k, v) -> request.header(k, v) }
                    if (body != null) request.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    val result = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
                    return result.statusCode() to result.body()
                }
                override fun get(uri: URI, headers: Map<String, String>) = call(uri, headers, null)
                override fun postJson(uri: URI, headers: Map<String, String>, body: ByteArray,
                                     current: () -> Boolean): Pair<Int, ByteArray> {
                    if (!current()) throw ServiceRequestNotSent("The handoff changed.")
                    val scan = JSONObject(body.decodeToString())
                    val path = scan.getString("path")
                    require(uri.path == "/api/v3/command" && path in listOf("$root/ok", "$root/lost"))
                    require(scan.getString("name") == kind.scanCommand && scan.getString("importMode") == "Copy")
                    check(path !in sent)
                    sent.add(path)
                    val result = call(uri, headers, body)
                    assertTrue(result.first in listOf(200, 201))
                    if (path == "$root/lost") throw IOException("Dropped accepted response")
                    return result
                }
            }
            fun reopen(target: MediaManagerKind = kind) =
                MediaManagerImport(target, transport, MediaManagerImport.Receipts(dir), pollDelayMs = 150)
            val wrong = MediaManagerKind.entries.single { it != kind }
            assertTrue(reopen(wrong).request(base, key, "$root/ok", null) is Outcome.Refused)
            assertTrue(sent.isEmpty())
            val first = reopen().request(base, key, "$root/ok", null)
            assertEquals(CommandState.COMPLETED, (first as? Outcome.Observed)?.state)
            val path = "$root/lost"
            assertEquals(Outcome.Uncertain, reopen().request(base, key, path, null))
            assertEquals("1", dir.listFiles()!!.single().readText())
            assertEquals(Outcome.AlreadyRequested(null), reopen().request(base, key, path, null))
            var recovered = reopen().check(base, key, path)
            for (poll in 1..30) {
                if ((recovered as? Outcome.Candidate)?.state == CommandState.COMPLETED) break
                delay(150)
                recovered = reopen().check(base, key, path)
            }
            assertEquals(CommandState.COMPLETED, (recovered as? Outcome.Candidate)?.state)
            assertNotEquals((first as Outcome.Observed).commandId, (recovered as Outcome.Candidate).commandId)
            assertEquals("1", dir.listFiles()!!.single().readText())
            assertEquals(Outcome.AlreadyRequested(null), reopen().request(base, key, path, null))
            assertEquals(listOf("$root/ok", path), sent)
        }
    }
}
