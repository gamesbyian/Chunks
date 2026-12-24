package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.RemoteFileRename
import io.github.gamesbyian.chunks.model.TorrentIdentity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** O103/O140: a remote rename is sent once, only onto a free name, and confirmed on the server's own disk. */
class ClientRenameTest {
    private val hash = "0123456789abcdef0123456789abcdef01234567"
    private val other = "fedcba9876543210fedcba9876543210fedcba98"

    private fun file(index: Int, path: String, done: Boolean = true, priority: ClientFilePriority = ClientFilePriority.NORMAL) =
        ClientFile(index, path, 10, if (done) 10 else 3, priority)
    private val show = listOf(file(0, "Show/a.mkv"), file(1, "Show/a.en.srt"), file(2, "Show/Extras/b.mkv"))

    /** A client whose server disk is a set of paths. It replaces files and reports success, as real ones do. */
    private inner class Fake(var files: List<ClientFile>, val disk: MutableSet<String>) : TorrentClient {
        override val kind = TorrentClientKind.DELUGE
        override val renamesFiles = true
        var problem: String? = null
        var siblings = mapOf<String, List<ClientFile>>()
        val sent = mutableListOf<ClientRename>()
        var movesDisk = true
        var fail: (ClientRename) -> Exception? = { null }
        var beforeFiles: (Fake) -> Unit = {}
        var reported: QBittorrentReportedIdentity? = null
        private fun row(id: String) = ClientTorrent(id, "n", ClientRunState.SEEDING, 1, 1, 0, 0, "/d",
            reportedBep52 = reported.takeIf { id == hash })
        override suspend fun session() = ClientSessionInfo(kind, "1", "/d", ClientCapability.entries.toSet(), emptySet())
        override suspend fun torrents() = listOf(row(hash)) + siblings.keys.map(::row)
        override suspend fun torrent(hash: String) = row(hash)
        override suspend fun files(hash: String): List<ClientFile> { beforeFiles(this); return siblings[hash] ?: files }
        override suspend fun renameProblem() = problem
        override suspend fun showsOnlyFirst(existing: String, absent: String) =
            disk.any { it == existing || it.startsWith("$existing/") } && disk.none { it == absent || it.startsWith("$absent/") }
        override suspend fun rename(hash: String, change: ClientRename) {
            sent += change
            fail(change)?.let { throw it }
            files = change.applied(files)
            if (movesDisk) disk.toList().filter { it == "/d/${change.from}" || it.startsWith("/d/${change.from}/") }.forEach {
                disk -= it; disk += "/d/" + change.to + it.removePrefix("/d/${change.from}")
            }
        }
        override suspend fun add(request: ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    private fun fake(files: List<ClientFile> = show) = Fake(files, files.map { "/d/" + it.path }.toMutableSet())
    private fun run(fake: Fake, vararg changes: ClientRename, reviewed: List<ClientFile> = show) = runBlocking {
        ClientOperations(fake, readbackAttempts = 2, readbackDelayMillis = 1).rename(hash, reviewed, changes.toList())
    }
    private val single = ClientRename.named(0, "Show/a.mkv", "b.mkv")

    @Test fun aVideoAndItsSubtitleAndAFolderAreRenamedAndConfirmed() {
        val fake = fake()
        val changes = RemoteFileRename.changes(show, RemoteFileRename.Choice(0, "Show/a.mkv"), "Show - S01E01.mkv")
        assertEquals(listOf("Show/Show - S01E01.mkv", "Show/Show - S01E01.en.srt"), changes.map { it.to })
        assertTrue(run(fake, *changes.toTypedArray()) is ClientOperationOutcome.Verified)
        assertTrue(run(fake, ClientRename.named(null, "Show", "Film"), reviewed = fake.files) is ClientOperationOutcome.Verified)
        assertEquals(setOf("/d/Film/Show - S01E01.mkv", "/d/Film/Show - S01E01.en.srt", "/d/Film/Extras/b.mkv"), fake.disk)
        assertEquals(3, fake.sent.size)
    }

    @Test fun anUnrelatedFileWithTheNewNameIsNeverReplaced() {
        val fake = fake().apply { disk += "/d/Show/b.mkv" }
        assertTrue(run(fake, single) is ClientOperationOutcome.Refused)
        val missing = fake().apply { disk -= "/d/Show/a.mkv" }
        assertTrue(run(missing, single) is ClientOperationOutcome.Refused)
        val old = fake().apply { problem = "Too old" }
        assertEquals(ClientOperationOutcome.Refused(hash, "Too old"), run(old, single))
        assertTrue(fake.sent.isEmpty() && missing.sent.isEmpty() && old.sent.isEmpty())
    }

    @Test fun anotherTransfersFilesAndNamesAreLeftAlone() {
        fun with(vararg paths: String) = fake().apply {
            siblings = mapOf(other to paths.mapIndexed { index, path -> file(index, path, done = false) })
        }
        assertTrue(run(with("Show/A.mkv"), single) is ClientOperationOutcome.Refused)
        assertTrue(run(with("Show/b.mkv"), single) is ClientOperationOutcome.Refused)
        assertTrue(run(with("Show/z.mkv"), ClientRename.named(null, "Show", "Film")) is ClientOperationOutcome.Refused)
        // It shares another file of this transfer, which this rename does not touch.
        assertTrue(run(with("Show/Extras/b.mkv", "Show/z.mkv"), single) is ClientOperationOutcome.Verified)
    }

    @Test fun aV2OrHybridJobIsFoundUnderItsCompleteRegistration() {
        val v2 = hash + "ab".repeat(12)
        for (v1 in listOf(null, other)) {
            val job = QBittorrentReportedIdentity(hash, TorrentIdentity(v1, v2), 7, "/d")
            assertTrue("v1=$v1", run(fake().apply { reported = job }, single) is ClientOperationOutcome.Verified)
            val shared = fake().apply { reported = job; siblings = mapOf("cd".repeat(20) to listOf(file(0, "Show/b.mkv"))) }
            assertTrue(run(shared, single) is ClientOperationOutcome.Refused)
            assertTrue(shared.sent.isEmpty())
        }
    }

    @Test fun aChangedListOrAnUnfinishedTransferSendsNothing() {
        val changed = fake(show.map { if (it.index == 2) it.copy(path = "Show/Extras/c.mkv") else it })
        assertTrue(run(changed, single) is ClientOperationOutcome.Refused)
        val partial = show.map { if (it.index == 2) it.copy(completedBytes = 1) else it }
        val unfinished = fake(partial)
        assertTrue(run(unfinished, single, reviewed = partial) is ClientOperationOutcome.Refused)
        assertTrue(changed.sent.isEmpty() && unfinished.sent.isEmpty())
        assertTrue(RemoteFileRename.choices(partial, "").isEmpty())
        // A skipped file does not hold up the others, but its folders stay as they are.
        val skipped = show.map { if (it.index == 2) it.copy(completedBytes = 1, priority = ClientFilePriority.SKIP) else it }
        assertEquals(listOf("Show/a.mkv", "Show/a.en.srt"), RemoteFileRename.choices(skipped, "").map { it.path })
        assertTrue(run(fake(skipped), single, reviewed = skipped) is ClientOperationOutcome.Verified)
    }

    @Test fun aNewNameThatIsOnlyInTheClientsListIsNotConfirmed() {
        val fake = fake().apply { movesDisk = false }
        assertTrue(run(fake, single) is ClientOperationOutcome.Pending)
        assertEquals(1, fake.sent.size)
    }

    @Test fun aSequenceStopsAtTheFirstUnconfirmedNameAndNeverRepeatsIt() {
        val changes = arrayOf(single, ClientRename.named(1, "Show/a.en.srt", "b.en.srt"), ClientRename.named(2, "Show/Extras/b.mkv", "c.mkv"))
        val lost = fake().apply { fail = { if (it.index == 1) ClientWriteUncertainException("lost") else null } }
        assertTrue(run(lost, *changes) is ClientOperationOutcome.Uncertain)
        assertEquals(listOf(0, 1), lost.sent.map { it.index })
        val refused = fake().apply { fail = { if (it.index == 1) ClientRefusedException("no") else null } }
        val outcome = run(refused, *changes)
        assertTrue("$outcome", outcome is ClientOperationOutcome.Pending && outcome.reason.startsWith("1 of 3"))
        assertEquals(listOf(0, 1), refused.sent.map { it.index })
    }

    @Test fun oneReceiptCoversTheWholeSequence() = runBlocking {
        var crossed = 0
        val fake = fake()
        val outcome = kotlinx.coroutines.withContext(ClientOperationWriteBoundary { crossed++; check(fake.sent.isEmpty()) }) {
            ClientOperations(fake, readbackAttempts = 2, readbackDelayMillis = 1).rename(hash, show,
                listOf(single, ClientRename.named(1, "Show/a.en.srt", "b.en.srt")))
        }
        assertTrue(outcome is ClientOperationOutcome.Verified)
        assertEquals(1, crossed)
    }

    @Test fun unsafeAndCollidingNamesAreRefusedBeforeAnyRead() {
        fun problem(index: Int?, from: String, name: String) = ClientRename.problem(show, listOf(ClientRename.named(index, from, name)))
        assertNull(problem(0, "Show/a.mkv", "b.mkv"))
        for (name in listOf("", " ", "..", "x/y", "x\\y", "a.mkv", "A.mkv", "a.en.srt", "extras", "b\n", " b", "é".repeat(128)))
            assertTrue(name, problem(0, "Show/a.mkv", name) != null)
        assertTrue(problem(null, "Show/Extras", "a.mkv") != null)
        assertTrue(ClientRename.problem(show, listOf(ClientRename(0, "Show/a.mkv", "Other/a2.mkv"))) != null)
        assertTrue(ClientRename.problem(show, listOf(ClientRename(0, "Show/Extras/b.mkv", "Show/Extras/c.mkv"))) != null)
    }

    private fun qbittorrent(api: String, names: String, calls: MutableList<String>) = QBittorrentClient(
        RemoteCredentials("https://example.invalid/", "alice", "test"), QBittorrentReadOnlyRpc.Wire { call ->
            fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
            calls += call.url.toString().substringAfter("/api/v2/") + (call.body?.let { "|" + String(it) } ?: "")
            when (call.url.path.substringAfter("/api/v2/")) {
                "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.", mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                "app/version" -> ok("v5.1.4")
                "app/webapiVersion" -> ok(api)
                "app/defaultSavePath" -> ok("/srv")
                "app/getDirectoryContent" -> if (call.url.query.endsWith("/gone")) QBittorrentReadOnlyRpc.Response(404, "") else ok(names)
                "torrents/renameFile", "torrents/renameFolder" -> ok("")
                else -> error("unexpected ${call.url.path}")
            }
        })

    @Test fun qBittorrentFiveListsTheFolderAndOlderVersionsAreNotAsked() = runBlocking {
        val calls = mutableListOf<String>()
        val client = qbittorrent("2.11.4", """["/srv/Show/a.mkv","/srv/Show/Taken.mkv"]""", calls)
        assertNull(client.renameProblem())
        assertTrue(client.showsOnlyFirst("/srv/Show/a.mkv", "/srv/Show/b & c.mkv"))
        assertEquals("app/getDirectoryContent?mode=all&dirPath=%2Fsrv%2FShow", calls.last())
        assertEquals(false, client.showsOnlyFirst("/srv/Show/a.mkv", "/srv/Show/taken.mkv"))
        assertEquals(false, client.showsOnlyFirst("/srv/Show/z.mkv", "/srv/Show/b.mkv"))
        assertTrue(client.showsOnlyFirst("/srv/Show/a.mkv", "/srv/gone/a.mkv"))
        assertTrue(runCatching { client.showsOnlyFirst("/srv/Show/a.mkv", "/srv/Show/.a.mkv") }.exceptionOrNull() is ClientRefusedException)
        client.rename(hash, ClientRename.named(0, "Show/a.mkv", "b & c.mkv"))
        assertEquals("torrents/renameFile|hash=$hash&oldPath=Show%2Fa.mkv&newPath=Show%2Fb+%26+c.mkv", calls.last())
        client.rename(hash, ClientRename.named(null, "Show", "Film"))
        assertEquals("torrents/renameFolder|hash=$hash&oldPath=Show&newPath=Film", calls.last())
        assertTrue(qbittorrent("2.9.3", "[]", mutableListOf()).renameProblem()!!.contains("qBittorrent 5"))
    }
}

/** Transmission 4.0 answers `free-space` for a file. 4.1 reports that it is not a folder. */
class TransmissionPathProbeTest {
    @Test fun anExistingFileIsToldApartFromAMissingNameInAnyLanguage() = kotlinx.coroutines.runBlocking {
        for (fileProblem in listOf(null, "Not a directory", "Kein Verzeichnis")) {
            val files = setOf("/data/Film/old.mkv", "/data/Film/theirs.mkv")
            val client = TransmissionClient(RemoteCredentials("http://127.0.0.1:19091/transmission/rpc", "user", "fixture"),
                TransmissionReadOnlyRpc.Wire { request ->
                    if (request.csrfSession == null) return@Wire TransmissionReadOnlyRpc.Response(409,
                        mapOf("X-Transmission-Session-Id" to listOf("fixture-token")), "")
                    val body = org.json.JSONObject(request.body.decodeToString())
                    assertEquals("free-space", body.getString("method"))
                    val path = body.getJSONObject("arguments").getString("path")
                    val problem = if (path in files) fileProblem else if (path == "/data/Film") null
                        else if (path.startsWith("/locked/")) "Permission denied" else "No such file or directory"
                    TransmissionReadOnlyRpc.Response(200, emptyMap(),
                        """{"result":"${problem ?: "success"}","arguments":{"path":"$path","size-bytes":${if (problem == null) 9 else -1}}}""")
                })
            assertTrue(client.showsOnlyFirst("/data/Film/old.mkv", "/data/Film/new.mkv"))
            assertFalse(client.showsOnlyFirst("/data/Film/old.mkv", "/data/Film/theirs.mkv"))
            assertFalse(client.showsOnlyFirst("/data/Film/gone.mkv", "/data/Film/new.mkv"))
            assertFalse(client.showsOnlyFirst("/locked/old.mkv", "/locked/new.mkv"))
            assertTrue(client.showsOnlyFirst("/data/Film", "/data/Film 2"))
        }
    }
}
