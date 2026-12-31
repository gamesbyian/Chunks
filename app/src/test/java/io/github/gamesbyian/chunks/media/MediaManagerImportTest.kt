package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.ServiceHttp
import io.github.gamesbyian.chunks.ServiceRequestNotSent
import java.io.IOException
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * F12.08 completion handoff: one authenticated, copy-only scan command per
 * folder, exact command readback, no resend after an uncertain reply, read-only
 * resolution, and definite refusals that send nothing.
 */
class MediaManagerImportTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = "0123456789abcdef0123456789abcdef"
    private val path = "/downloads/complete/Example Show S01"

    private class Fake(val kind: MediaManagerKind) : ServiceHttp {
        val posts = mutableListOf<JSONObject>()
        val gets = mutableListOf<String>()
        var statuses = ArrayDeque(listOf("queued", "started", "completed"))
        var postReply: () -> Pair<Int, ByteArray> = { 201 to command(41, "queued").toByteArray() }
        var listReply: () -> String = { "[]" }
        var anonymousStatus = 401
        var onGet: (URI, Boolean) -> Unit = { _, _ -> }

        var detail: String? = null
        fun command(id: Long, status: String, path: String = "/downloads/complete/Example Show S01") = JSONObject()
            .put("id", id).put("name", kind.scanCommand).put("status", status)
            .put("message", "Scan $status")
            .put("body", JSONObject().put("name", kind.scanCommand).put("path", path).put("importMode", "copy")).toString()

        override fun get(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray> {
            gets += uri.rawPath
            val signed = headers["X-Api-Key"] != null
            onGet(uri, signed)
            return when (uri.rawPath) {
                "/api/v3/system/status" -> if (!signed) anonymousStatus to ByteArray(0)
                    else 200 to JSONObject().put("appName", kind.title)
                        .put("version", if (kind == MediaManagerKind.SONARR) "4.0.20.3014" else "7.0.3.10918")
                        .toString().toByteArray()
                "/api/v3/health" -> 200 to "[]".toByteArray()
                "/api/v3/command" -> 200 to listReply().toByteArray()
                "/api/v3/command/41" -> 200 to (detail ?: command(41, statuses.removeFirstOrNull() ?: "completed")).toByteArray()
                else -> 404 to ByteArray(0)
            }
        }

        override fun postJson(uri: URI, headers: Map<String, String>, body: ByteArray,
                             current: () -> Boolean): Pair<Int, ByteArray> {
            if (!current()) throw ServiceRequestNotSent("The handoff changed.")
            check(uri.rawPath == "/api/v3/command" && headers["X-Api-Key"] != null)
            posts += JSONObject(body.decodeToString())
            return postReply()
        }
    }

    private fun adapter(fake: Fake) = MediaManagerImport(fake.kind, fake, MediaManagerImport.Receipts(), pollDelayMs = 0)

    @Test fun sendsOneCopyOnlyScanAndFollowsTheExactCommandToCompletion() = runBlocking {
        for (kind in MediaManagerKind.entries) {
            val fake = Fake(kind)
            val result = adapter(fake).request("https://manager.example", key, "$path/", HASH)
            assertEquals(MediaManagerImport.Outcome.Observed(41, MediaManagerImport.CommandState.COMPLETED, "Scan completed"), result)
            val sent = fake.posts.single()
            assertEquals(kind.scanCommand, sent.getString("name"))
            assertEquals(path, sent.getString("path"))
            assertEquals("Copy", sent.getString("importMode"))
            assertEquals(HASH.uppercase(), sent.getString("downloadClientId"))
            // Authenticated identity is rechecked before the write.
            assertTrue(fake.gets.indexOf("/api/v3/system/status") < fake.gets.indexOf("/api/v3/command/41"))
        }
    }

    @Test fun expiredOwnerStopsPreflightBeforeTheNextSignedRead() = runBlocking {
        val fake = Fake(MediaManagerKind.SONARR)
        val live = java.util.concurrent.atomic.AtomicBoolean(true)
        fake.onGet = { uri, signed ->
            if (uri.path.endsWith("/system/status") && !signed) live.set(false)
        }
        assertTrue(adapter(fake).request("https://manager.example", key, path, null, current = live::get)
            is MediaManagerImport.Outcome.Refused)
        assertEquals(listOf("/api/v3/system/status"), fake.gets)
        assertTrue(fake.posts.isEmpty())
    }

    @Test fun expiredOwnerKeepsTheAcknowledgedReceiptWithoutPollingOrReplaying() = runBlocking {
        val fake = Fake(MediaManagerKind.SONARR)
        val live = java.util.concurrent.atomic.AtomicBoolean(true)
        fake.postReply = {
            live.set(false)
            201 to fake.command(41, "queued").encodeToByteArray()
        }
        val importer = adapter(fake)
        assertEquals(MediaManagerImport.Outcome.Uncertain,
            importer.request("https://manager.example", key, path, null, current = live::get))
        assertFalse("/api/v3/command/41" in fake.gets)
        assertEquals(MediaManagerImport.Outcome.AlreadyRequested(41),
            importer.request("https://manager.example", key, path, null))
        assertEquals(1, fake.posts.size)
    }

    @Test fun cancellationBeforeDispatchReleasesOnlyTheUnsentClaim() = runBlocking {
        val fake = Fake(MediaManagerKind.SONARR)
        val importer = adapter(fake)
        val failure = runCatching {
            importer.request("https://manager.example", key, path, null,
                onDispatch = { throw kotlinx.coroutines.CancellationException("fixture left before dispatch") })
        }.exceptionOrNull()
        assertTrue(failure is kotlinx.coroutines.CancellationException)
        assertTrue(fake.posts.isEmpty())
        assertTrue(importer.request("https://manager.example", key, path, null) is MediaManagerImport.Outcome.Observed)
        assertEquals(1, fake.posts.size)
    }

    @Test fun aSecondRequestForTheSameFolderIsNeverSentAndCheckIsReadOnly() = runBlocking {
        val fake = Fake(MediaManagerKind.SONARR)
        val adapter = adapter(fake)
        adapter.request("https://manager.example", key, path, null)
        assertEquals(MediaManagerImport.Outcome.AlreadyRequested(41L), adapter.request("https://manager.example", key, path, null))
        val checked = adapter.check("https://manager.example", key, path)
        assertTrue(checked is MediaManagerImport.Outcome.Observed)
        assertEquals(1, fake.posts.size)
    }

    /**
     * Process death after dispatch: the claim was recorded before the request, so a fresh
     * process reopening the same store reports the folder as already requested, never sends
     * again, and shows a possible match without attributing an earlier scan to the lost response.
     */
    @Test fun anAmbiguousDispatchSurvivesProcessDeathAndIsNeverResent() = runBlocking {
        val dir = temp.newFolder("receipts")
        val fake = Fake(MediaManagerKind.SONARR)
        fake.postReply = { throw IOException("process killed while the request was in flight") }
        fun reopened() = MediaManagerImport(fake.kind, fake, MediaManagerImport.Receipts(dir), pollDelayMs = 0)
        assertEquals(MediaManagerImport.Outcome.Uncertain, reopened().request("https://manager.example", key, path, null))
        assertEquals(1, fake.posts.size)
        // Neither the marker nor its name discloses the service, directory or sign-in.
        assertEquals("1", dir.listFiles()!!.single().readText())
        assertTrue(dir.list()!!.none { it.contains("manager") || it.contains("downloads") || it.contains(key) })
        val restarted = reopened()
        assertEquals(MediaManagerImport.Outcome.AlreadyRequested(null),
            restarted.request("https://manager.example", key, path, null))
        assertEquals(MediaManagerImport.Outcome.Uncertain, restarted.check("https://manager.example", key, path))
        assertEquals(1, fake.posts.size)
        // A sole matching command may still belong to an earlier request.
        fake.listReply = { "[${fake.command(41, "queued")}]" }
        fake.statuses = ArrayDeque(listOf("started"))
        assertEquals(MediaManagerImport.Outcome.Candidate(41, MediaManagerImport.CommandState.STARTED),
            reopened().check("https://manager.example", key, path))
        for (state in listOf(MediaManagerImport.CommandState.COMPLETED, MediaManagerImport.CommandState.FAILED)) {
            fake.statuses = ArrayDeque(listOf(state.name.lowercase()))
            assertEquals(MediaManagerImport.Outcome.Candidate(41, state),
                reopened().check("https://manager.example", key, path))
            assertEquals(MediaManagerImport.Outcome.AlreadyRequested(null),
                reopened().request("https://manager.example", key, path, null))
            assertEquals("1", dir.listFiles()!!.single().readText())
        }
        assertEquals(1, fake.posts.size)
    }

    @Test fun anAcceptedCommandSurvivesProcessDeathByItsIdAndAFailedFinalStateReleasesIt() = runBlocking {
        val dir = temp.newFolder("receipts")
        val fake = Fake(MediaManagerKind.RADARR)
        fake.statuses = ArrayDeque(listOf("queued"))
        val first = MediaManagerImport(fake.kind, fake, MediaManagerImport.Receipts(dir), pollDelayMs = 0, polls = 1)
        assertEquals(MediaManagerImport.Outcome.Observed(41, MediaManagerImport.CommandState.QUEUED, "Scan queued"),
            first.request("https://manager.example", key, path, null))
        val restarted = MediaManagerImport(fake.kind, fake, MediaManagerImport.Receipts(dir), pollDelayMs = 0)
        assertEquals(MediaManagerImport.Outcome.AlreadyRequested(41L),
            restarted.request("https://manager.example", key, path, null))
        fake.statuses = ArrayDeque(listOf("failed"))
        assertTrue(restarted.check("https://manager.example", key, path) is MediaManagerImport.Outcome.Observed)
        assertEquals(0, dir.list()!!.size)
        assertEquals(1, fake.posts.size)
    }

    @Test fun aClaimThatCannotBeRecordedIsNeverSent() = runBlocking {
        val blocked = temp.newFile("not-a-directory")
        val fake = Fake(MediaManagerKind.SONARR)
        val adapter = MediaManagerImport(fake.kind, fake, MediaManagerImport.Receipts(blocked), pollDelayMs = 0)
        assertEquals(MediaManagerImport.Outcome.Refused(MediaManagerImport.NOT_RECORDED),
            adapter.request("https://manager.example", key, path, null))
        assertEquals(0, fake.posts.size)
    }

    @Test fun legacyClaimStillBlocksOnlyTheOriginalManagerFolder() {
        val dir = temp.newFolder("legacy")
        val oldKey = "SONARR\u0000https://manager.example\u0000$path"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(oldKey.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        val marker = java.io.File(dir, "$digest.claim")
        marker.writeText(oldKey)
        val id = java.io.File(dir, "$digest.id")
        for (untrusted in listOf("41", "ack-v1:41", "ack-v1:0\n", "ack-v1:41\nextra")) {
            id.writeText(untrusted)
            assertEquals(true to null, MediaManagerImport.Receipts(dir).lookup(oldKey))
        }
        val store = MediaManagerImport.Receipts(dir)
        assertFalse(store.claim(oldKey))
        assertTrue(store.claim("$oldKey-other"))
        assertEquals(oldKey, marker.readText())
        assertEquals("1", dir.listFiles()!!.single { it != marker && it.extension == "claim" }.readText())
        val restarted = MediaManagerImport.Receipts(dir)
        assertFalse(restarted.claim(oldKey))
        assertFalse(restarted.claim("$oldKey-other"))
    }

    @Test fun aCorruptCommandRecordStaysUncertainAndBlocksASecondSend() = runBlocking {
        val dir = temp.newFolder("receipts")
        val fake = Fake(MediaManagerKind.SONARR)
        fake.postReply = { throw IOException("lost") }
        MediaManagerImport(fake.kind, fake, MediaManagerImport.Receipts(dir), pollDelayMs = 0)
            .request("https://manager.example", key, path, null)
        val claim = dir.listFiles()!!.single()
        java.io.File(dir, claim.name.removeSuffix(".claim") + ".id").writeText("not-a-number")
        claim.writeBytes(byteArrayOf(-1, -2, -3))
        assertEquals(MediaManagerImport.Outcome.AlreadyRequested(null),
            MediaManagerImport(fake.kind, fake, MediaManagerImport.Receipts(dir), pollDelayMs = 0)
                .request("https://manager.example", key, path, null))
        assertEquals(1, fake.posts.size)
    }

    @Test fun aLostReplyIsUncertainNeverResentAndShowsOnlyACandidate() = runBlocking {
        val fake = Fake(MediaManagerKind.RADARR)
        fake.postReply = { throw IOException("connection reset after the request") }
        val adapter = adapter(fake)
        assertEquals(MediaManagerImport.Outcome.Uncertain, adapter.request("https://manager.example", key, path, null))
        assertEquals(MediaManagerImport.Outcome.AlreadyRequested(null), adapter.request("https://manager.example", key, path, null))
        assertEquals(1, fake.posts.size)
        // The manager has no matching command: still uncertain, still nothing resent.
        assertEquals(MediaManagerImport.Outcome.Uncertain, adapter.check("https://manager.example", key, path))
        // Two matching commands are ambiguous; another folder's command never matches.
        fake.listReply = { "[${fake.command(41, "completed")},${fake.command(42, "completed")}]" }
        assertEquals(MediaManagerImport.Outcome.Uncertain, adapter.check("https://manager.example", key, path))
        assertTrue(fake.gets.none { it == "/api/v3/command/41" || it == "/api/v3/command/42" })
        fake.listReply = { "[${fake.command(41, "completed")},${fake.command(42, "completed", "/other")}]" }
        // The single match is then read back fresh by id; its live state is what is reported.
        fake.statuses = ArrayDeque(listOf("completed"))
        assertEquals(MediaManagerImport.Outcome.Candidate(41, MediaManagerImport.CommandState.COMPLETED),
            adapter.check("https://manager.example", key, path))
        assertEquals(1, fake.gets.count { it == "/api/v3/command/41" })
        assertEquals(1, fake.posts.size)
    }

    @Test fun definiteRefusalsSendNothingOrReleaseOnlyAfterAuthorizationRefusal() = runBlocking {
        val fake = Fake(MediaManagerKind.SONARR)
        val adapter = adapter(fake)
        for (bad in listOf("relative/folder", "/downloads/../etc", "/a\u0000b", "")) {
            assertTrue(adapter.request("https://manager.example", key, bad, null) is MediaManagerImport.Outcome.Refused)
        }
        assertTrue(adapter.request("http://manager.example", key, path, null) is MediaManagerImport.Outcome.Refused)
        assertTrue(adapter.request("https://manager.example", "short", path, null) is MediaManagerImport.Outcome.Refused)
        assertTrue(adapter.request("https://manager.example", key, path, "not-a-hash") is MediaManagerImport.Outcome.Refused)
        fake.anonymousStatus = 200
        assertTrue(adapter.request("https://manager.example", key, path, null) is MediaManagerImport.Outcome.Refused)
        assertEquals(0, fake.posts.size)
        fake.anonymousStatus = 401
        fake.postReply = { throw ServiceRequestNotSent("refused before connecting") }
        assertTrue(adapter.request("https://manager.example", key, path, null) is MediaManagerImport.Outcome.Refused)
        fake.postReply = { 401 to ByteArray(0) }
        assertTrue(adapter.request("https://manager.example", key, path, null) is MediaManagerImport.Outcome.Refused)
        assertEquals(2, fake.posts.size)
        // A wrong command echoed back is not acceptance.
        fake.postReply = { 201 to fake.command(41, "queued", "/other").toByteArray() }
        assertEquals(MediaManagerImport.Outcome.Uncertain, adapter.request("https://manager.example", key, path, null))
    }

    @Test fun terminalReplyAndUnrelatedReadbacksCannotReleaseTheClaim() = runBlocking {
        val fake = Fake(MediaManagerKind.SONARR)
        val adapter = adapter(fake)
        val failure = fake.command(41, "failed")
        fake.postReply = { 201 to failure.encodeToByteArray() }
        fake.detail = fake.command(41, "failed", "/other")
        val address = "https://manager.example"
        assertEquals(MediaManagerImport.Outcome.Uncertain, adapter.request(address, key, path, null))
        for (wrong in listOf(failure.replace("copy", "move"), failure.replaceFirst(fake.kind.scanCommand, "Other"),
            fake.command(42, "failed"), failure.replace("copy", "auto"))) {
            fake.detail = wrong
            assertEquals(MediaManagerImport.Outcome.Uncertain, adapter.check(address, key, path))
            assertEquals(MediaManagerImport.Outcome.AlreadyRequested(41L), adapter.request(address, key, path, null))
        }
        assertEquals(1, fake.posts.size)
    }

    @Test fun onlyAFinalFailureReadBackPermitsAnotherRequest() = runBlocking {
        val fake = Fake(MediaManagerKind.SONARR)
        fake.statuses = ArrayDeque(listOf("failed"))
        val adapter = adapter(fake)
        val first = adapter.request("https://manager.example", key, path, null)
        assertEquals(MediaManagerImport.CommandState.FAILED, (first as MediaManagerImport.Outcome.Observed).state)
        fake.statuses = ArrayDeque(listOf("completed"))
        assertTrue(adapter.request("https://manager.example", key, path, null) is MediaManagerImport.Outcome.Observed)
        assertEquals(2, fake.posts.size)
    }

    private companion object { const val HASH = "0123456789abcdef0123456789abcdef01234567" }
}
