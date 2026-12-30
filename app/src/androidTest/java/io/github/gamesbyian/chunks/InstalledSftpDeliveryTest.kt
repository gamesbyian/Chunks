package io.github.gamesbyian.chunks

import androidx.test.platform.app.InstrumentationRegistry
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import io.github.gamesbyian.chunks.engine.LocalTransferState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Rule
import io.github.gamesbyian.chunks.storage.SftpDelivery
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.seedingIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.storage.sha256
import org.libtorrent4j.TorrentBuilder
import java.util.UUID
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class InstalledSftpDeliveryTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private fun waitText(label: String) {
        ui.waitUntil(30_000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun tap(label: String) {
        waitText(label)
        ui.onNodeWithText(label).performScrollTo().performClick()
    }

    private fun type(field: String, value: String) {
        ui.onNodeWithTag("sftp.$field").performScrollTo().performTextReplacement(value)
    }

    @Test fun recoverAnInterruptedCopyWithoutRewritingThePartial() {
        val fixture = File(InstrumentationRegistry.getInstrumentation().targetContext.dataDir, "sftp-fixture")
        assumeTrue(fixture.isFile)
        val (pin, password) = fixture.readLines()
        val url = "sftp://127.0.0.1:42224/delivery"
        val id = "0123456789abcdef0123456789abcdef"
        val bytes = ByteArray(131071) { (it % 251).toByte() }
        var opened = false
        var blocks = 0
        val receipt = object : SftpDelivery.Receipt {
            override fun beforeResume(attempt: String) { assertTrue(opened) }
            override fun resumeCreated(uid: Int) { assertTrue(opened) }
            override fun beforeCreate() { assertFalse(opened) }
            override fun created(uid: Int) { opened = true }
        }
        val wrong = SftpDelivery(url, "fixture", "SHA256:" + "A".repeat(43))
        assertThrows(IOException::class.java) { wrong.deliver(password, id, bytes, false, { true }, receipt) }
        assertFalse(opened)
        val sharedParent = SftpDelivery("sftp://127.0.0.1:42224/shared/child", "fixture", pin)
        assertThrows(IOException::class.java) { sharedParent.deliver(password, id, bytes, false, { true }, receipt) }
        assertFalse(opened)
        val delivery = SftpDelivery(url, "fixture", pin)
        assertThrows(IOException::class.java) { delivery.readBack(password, id, bytes) { true } }
        try {
            delivery.deliver(password, id, bytes, false, { !opened || blocks++ == 0 }, receipt)
            fail("Revocation should stop the transfer")
        } catch (failure: IOException) {
            if (!opened) throw failure
        }
        val altered = bytes.clone().also { it[0] = 42 }
        assertThrows(IOException::class.java) { delivery.deliver(password, id, altered, true, { true }, receipt) }
        assertTrue(delivery.deliver(password, id, bytes, true, { true }, receipt))
        assertTrue(delivery.deliver(password, id, bytes, true, { true }, receipt))
        assertThrows(IOException::class.java) { delivery.readBack(password, id, altered) { true } }
        assertTrue(delivery.readBack(password, id, bytes) { true })
        assertTrue(delivery.progress(password, id, bytes, emptyArray()) { true }.published)
        assertThrows(IOException::class.java) { delivery.progress(password, id, altered, emptyArray()) { true } }
        checkTunnel(pin, password, id, bytes, true)
        checkTunnel(pin, password, id, bytes, false)
    }

    private fun checkTunnel(pin: String, password: String, id: String, bytes: ByteArray, allow: Boolean) {
        val group = WebTraffic.SFTP
        WebTraffic.initialize(InstrumentationRegistry.getInstrumentation().targetContext)
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { proxy ->
            proxy.soTimeout = 15000
            val config = "127.0.0.1:${proxy.localPort}\nssh.example=93.184.216.34"
            val previous = group.raw()
            assertTrue(group.save(previous, config))
            val lease = group.lease()
            val place = sftpDestination("sftp://ssh.example:42224/delivery", "fixture", pin, lease)
            val request = java.util.concurrent.CompletableFuture<String>()
            kotlin.concurrent.thread(isDaemon = true) {
                proxy.accept().use { socket ->
                    socket.soTimeout = 15000
                    val input = socket.getInputStream()
                    val header = StringBuilder()
                    while (!header.endsWith("\r\n\r\n") && header.length < 4096) {
                        val byte = input.read()
                        if (byte < 0) break
                        header.append(byte.toChar())
                    }
                    request.complete(header.toString())
                    val output = socket.getOutputStream()
                    if (!allow) output.write("HTTP/1.1 407 Denied\r\n\r\n".toByteArray())
                    else java.net.Socket("127.0.0.1", 42224).use { upstream ->
                        upstream.soTimeout = 15000
                        output.write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
                        kotlin.concurrent.thread(isDaemon = true) {
                            try { input.copyTo(upstream.getOutputStream()) } catch (_: IOException) {}
                        }
                        try { upstream.getInputStream().copyTo(output) } catch (_: IOException) {}
                    }
                }
            }
            try {
                fun read() = place.readBack(password, id, bytes) { lease.current() }
                if (allow) assertTrue(read()) else assertThrows(IOException::class.java) { read() }
                assertEquals("CONNECT 93.184.216.34:42224 HTTP/1.1\r\nHost: 93.184.216.34:42224\r\n\r\n",
                    request.get(5, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                assertTrue(group.save(config, previous))
            }
            assertFalse(lease.current())
            assertThrows(IOException::class.java) { place.readBack(password, id, bytes) { true } }
        }
    }

    /** The production runner with the device's Keystore, descriptors and password sign-in, continued after a restart. */
    @Test fun aFinishedFolderIsDeliveredAfterARestartWithItsKeptPassword() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = File(context.dataDir, "sftp-fixture")
        assumeTrue(fixture.isFile)
        val (pin, password) = fixture.readLines()
        WebTraffic.initialize(context)
        val save = java.nio.file.Files.createTempDirectory(context.filesDir.toPath(), "finished").toFile()
        val show = File(save, "Show").apply { check(File(this, "Subs").mkdirs()) }
        File(show, "one.mkv").writeBytes(ByteArray(300_000) { (it % 233).toByte() })
        File(show, "Subs/en.srt").writeBytes(ByteArray(9_000) { (it % 229).toByte() })
        val torrent = TorrentBuilder().path(show).pieceSize(16384).generate().entry().bencode()
        val engine = LocalEngineHolder.get(context)
        val added = (engine.addStoppedChecked(torrent, save, TorrentMetainfoReader.inspectV2(torrent).identity)
            as LocalAddResult.AddedStopped).status
        val place = requireNotNull(io.github.gamesbyian.chunks.storage.SftpReadPlace.of("127.0.0.1:42224", "fixture", pin, "/finished"))
        val owner = requireNotNull(added.seedingIdentity())
        try {
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
            val rule = LocalFolderDeliveries.Rule(owner, added.infoHash, added.addedAtEpochMillis,
                SftpReadRoutes.encode(place), "Show", unmetered = false, charging = false)
            assertTrue(LocalFolderDeliveries.confirm(context, rule, password, keepPassword = true))
            LocalFolderDeliveries.restart()
            LocalFolderDeliveries.load(context)
            val deadline = System.nanoTime() + 60_000_000_000L
            while (LocalFolderDeliveries.rules[owner]?.phase != LocalFolderDeliveries.Phase.DONE) {
                check(System.nanoTime() < deadline) { "${LocalFolderDeliveries.rules[owner]?.phase} ${LocalFolderDeliveries.rules[owner]?.note}" }
                LocalFolderDeliveryRunner.observe(context, engine, engine.list()) { true }
                Thread.sleep(200)
            }
            assertTrue(context.getSharedPreferences("folder_delivery_sign_in", 0).all.isEmpty())
            assertEquals(300_000L, File(show, "one.mkv").length())
        } finally {
            LocalFolderDeliveries.forget(context, owner)
            engine.removeKeepingData(added.infoHash)
            save.deleteRecursively()
        }
    }

    private companion object {
        val process = UUID.randomUUID().toString()
    }

    @Test fun recoverTwoPendingFolderMembersWithoutReplayingEitherUpload() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(File(context.dataDir, "dav-fixture").isFile)
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "dav-batch").toFile()
        val folder = root.resolve("Scores").apply { check(mkdir()) }
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            val originals = mapOf("One.bin" to ByteArray(16384) { (it % 241).toByte() },
                "Two.bin" to ByteArray(32768) { (it % 251).toByte() })
            originals.forEach { (name, bytes) -> folder.resolve(name).writeBytes(bytes) }
            engine.start()
            val torrent = TorrentBuilder().path(folder).pieceSize(16384).flags(TorrentBuilder.V1_ONLY)
                .generate().entry().bencode()
            val added = (engine.addStopped(torrent, root) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(added.infoHash).outcome)
            ui.waitUntil(30000) { engine.status(added.infoHash)?.state == LocalTransferState.SEEDING }
            val members = LocalWebDavDelivery.reviewSources(engine, requireNotNull(engine.status(added.infoHash)))
            assertEquals(originals.keys, members.map { it.name }.toSet())
            val reports = listOf(49151L, 49152L, 32768L).iterator()
            val (destination, verbs) = installedDav(context, false, quotaReports = reports)
            val journal = LocalWebDavReceiptJournal(context)
            val place = destination.place.scope
            val check = DeliveryFolderCheck(journal, place)
            val original = check.plan(members.map { DeliveryFolderCheck.Member(it.scope, it.size) })
            val selection = members.map { it.scope }.toSet()
            ui.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        DeliveryFolderPanel(members, destination, null, emptyMap(), {}, { true }) { error("Unexpected navigation") }
                    }
                }
            }
            tap("Find saved receipts for these files")
            for (member in members) tap("Include ${member.memberPath} in sync")
            assertEquals(listOf("PROPFIND"), verbs)
            tap("Require enough reported space before upload")
            tap("Sync 2 missing files to WebDAV")
            waitText("0 of 2 new copies verified. WebDAV reported 49151 bytes available for 49152 bytes. No upload started.")
            assertEquals(listOf("PROPFIND"), verbs)
            tap("Find saved receipts for these files")
            for (member in members) tap("Include ${member.memberPath} in sync")
            tap("Sync 2 missing files to WebDAV")
            ui.waitUntil(30000) { journal.findPending(members.first().scope, place) != null }
            val first = requireNotNull(journal.findPending(members.first().scope, place))
            waitText("0 of 2 new copies verified. Check ${first.name} before continuing.")
            assertEquals(listOf("PROPFIND", "PUT"), verbs)
            assertNull(journal.findPending(members.last().scope, place))
            // A stale selection cannot continue after a lost reply. Fresh review restores only unsent work.
            assertThrows(IllegalStateException::class.java) {
                DeliveryFolderSync(context, members, destination).copy(original, selection, { true }, {}, { _, _ -> })
            }
            tap("Find saved receipts for these files")
            waitText("Remove ${members.last().memberPath} from sync")
            tap("Sync 1 missing file to WebDAV")
            ui.waitUntil(30000) { journal.findPending(members.last().scope, place) != null }
            assertFalse(reports.hasNext())
            val pending = members.map { requireNotNull(journal.findPending(it.scope, place)) }
            waitText("0 of 1 new copies verified. Check ${pending.last().name} before continuing.")
            tap("Find saved receipts for these files")
            pending.forEach { waitText("Pending delivery · ${it.name}") }
            assertEquals(listOf("PROPFIND", "PUT", "PUT"), verbs)
            tap("Check and confirm pending deliveries")
            waitText("2 deliveries confirmed in this check.")
            assertEquals(listOf("PROPFIND", "PUT", "PUT", "GET", "GET"), verbs)
            for ((source, before) in members.zip(pending)) {
                assertNull(journal.findPending(source.scope, place))
                assertEquals(before, journal.verified(source.scope, place).single())
                assertArrayEquals(originals.getValue(source.name), folder.resolve(source.name).readBytes())
            }
            val member = members.first()
            val confirmed = pending.first()
            assertNull(WebDavRetrieval.copy(context, member, destination, confirmed) { false })
            assertNull(WebDavRetrieval.copy(context, member, destination, pending.last()) { true })
            assertNull(WebDavRetrieval.copy(context, member, destination, confirmed.copy(digest = "0".repeat(64))) { true })
            assertEquals(5, verbs.size)
            var saved = 0L
            assertNull(WebDavRetrieval.copy(context, member, destination, confirmed, { saved = it }) { saved == 0L })
            assertTrue(saved in 1 until member.size)
            assertEquals(6, verbs.size)
            val davCache = RetrievalCheckpoint.dav(context, member, destination, confirmed)
            assertNull(davCache.review { false })
            val preview = java.util.concurrent.FutureTask { davCache.review { true } }
            val worker = Thread(preview, "checkpoint-preview")
            val checkedCache = try {
                synchronized(WebDavRetrieval) {
                    worker.start()
                    requireNotNull(preview.get(5, java.util.concurrent.TimeUnit.SECONDS))
                }
            } finally {
                preview.cancel(true)
                worker.join(1_000)
            }
            assertTrue(checkedCache.size > saved)
            assertFalse(davCache.discard(checkedCache) { false })
            assertFalse(RetrievalCheckpoint.dav(context, member, destination, pending.last()).discard(checkedCache) { true })
            val downloaded = requireNotNull(WebDavRetrieval.copy(context, member, destination, confirmed) { true })
            try {
                assertFalse(davCache.discard(checkedCache) { true })
                assertFalse(downloaded.recovered)
                assertEquals(saved, downloaded.priorBytes)
                assertArrayEquals(originals.getValue(member.name),
                    requireNotNull(context.contentResolver.openInputStream(downloaded.uri)).use { it.readBytes() })
                val later = requireNotNull(WebDavRetrieval.copy(context, member, destination, confirmed) { true })
                assertTrue(later.recovered)
                assertEquals(downloaded.uri, later.uri)
                assertEquals(listOf("PROPFIND", "PUT", "PUT", "GET", "GET", "GET", "GET"), verbs)
                val batch = DeliveryFolderSync(context, members, destination)
                val checked = check.plan(members.map { DeliveryFolderCheck.Member(it.scope, it.size) })
                assertThrows(IllegalArgumentException::class.java) {
                    batch.retrieve(checked.reversed(), { true }, {}, { _, _ -> error("Wrong selection") })
                }
                var authorized = true
                assertThrows(IllegalStateException::class.java) {
                    batch.retrieve(checked, { authorized }, {}) { _, seen ->
                        assertEquals(downloaded.uri, seen.uri)
                        authorized = false
                    }
                }
                assertEquals(7, verbs.size)
                tap("Reload verified copies")
                tap("Copy or resume 2 files to Downloads")
                ui.waitUntil(30000) {
                    ui.onAllNodesWithText("2 of 2 verified in Downloads.", substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                val second = requireNotNull(WebDavRetrieval.copy(context, members.last(), destination, pending.last()) { true })
                try {
                    assertTrue(second.recovered)
                    assertNotEquals(downloaded.uri, second.uri)
                    assertArrayEquals(originals.getValue(members.last().name),
                        requireNotNull(context.contentResolver.openInputStream(second.uri)).use { it.readBytes() })
                    assertEquals(8, verbs.size)
                } finally {
                    assertEquals(1, context.contentResolver.delete(second.uri, null, null))
                }
            } finally {
                assertEquals(1, context.contentResolver.delete(downloaded.uri, null, null))
            }
            assertNull(WebDavRetrieval.copy(context, member, destination, confirmed) { true })
            assertEquals(8, verbs.size)
            val alias = requireNotNull(io.github.gamesbyian.chunks.storage.WebDavPlace.review(
                "https://DAV.interop.example:443/%63ollection/", "receiver", "separate"))
            assertTrue(destination.place.sameFolder(alias))
            val (mirror, requests) = installedDav(context, false, mirror = true)
            val escaped = requireNotNull(io.github.gamesbyian.chunks.storage.WebDavPlace.review(
                mirror.place.collection.toString().replace("/mirror/", "/%6Dirror/"), mirror.place.principal, "fixture"))
            assertTrue(escaped.sameFolder(mirror.place))
            assertFalse(escaped.relayDestination())
            assertTrue(mirror.place.relayDestination())
            fun relay(saved: LocalWebDavReceiptJournal.Pending = confirmed, allowed: Boolean = true) =
                LocalWebDavDelivery.relay(context, member, destination, saved, mirror) { allowed }
            assertTrue(LocalWebDavDelivery.relay(context, member, destination, confirmed, destination) { true }
                is LocalWebDavDelivery.Outcome.Refused)
            assertTrue(relay(allowed = false) is LocalWebDavDelivery.Outcome.Refused)
            assertTrue(relay(confirmed.copy(digest = "0".repeat(64))) is LocalWebDavDelivery.Outcome.Refused)
            assertEquals(8, verbs.size)
            assertEquals(listOf("PROPFIND"), requests)
            var prefix = 0L
            val stopped = LocalWebDavDelivery.relay(context, member, destination, confirmed, mirror,
                checkpoint = { prefix = it }) { prefix == 0L }
            assertTrue(stopped is LocalWebDavDelivery.Outcome.Refused)
            assertTrue(prefix in 1 until confirmed.size)
            assertNull(journal.findPending(member.scope, mirror.place.scope))
            assertEquals(listOf("PROPFIND"), requests)
            assertTrue(relay() is LocalWebDavDelivery.Outcome.Held)
            val intent = requireNotNull(journal.findPending(member.scope, mirror.place.scope))
            assertEquals(confirmed.digest, intent.digest)
            assertTrue(relay() is LocalWebDavDelivery.Outcome.Refused)
            assertTrue(LocalWebDavDelivery.checkPrior(context, member, mirror.owner, mirror, intent) { true }
                is LocalWebDavDelivery.Outcome.Verified)
            assertTrue(relay() is LocalWebDavDelivery.Outcome.Refused)
            assertEquals(10, verbs.size)
            assertEquals(listOf("PROPFIND", "PUT", "GET"), requests)
            val sync = DeliveryFolderSync(context, members, destination)
            val rows = check.plan(members.map { DeliveryFolderCheck.Member(it.scope, it.size) })
            assertThrows(IllegalArgumentException::class.java) { sync.relay(rows.reversed(), mirror) { true } }
            assertThrows(IllegalStateException::class.java) { sync.relay(rows, mirror) { false } }
            assertTrue(sync.relay(rows, mirror) { true }.startsWith("1 of 2"))
            val remaining = members.last()
            val interrupted = requireNotNull(journal.findPending(remaining.scope, mirror.place.scope))
            assertTrue(LocalWebDavDelivery.checkPrior(context, remaining, mirror.owner, mirror, interrupted) { true }
                is LocalWebDavDelivery.Outcome.Verified)
            assertTrue(sync.relay(rows, mirror) { true }.startsWith("2 of 2"))
            assertEquals(11, verbs.size)
            assertEquals(listOf("PROPFIND", "PUT", "GET", "GET", "PUT", "GET", "GET", "GET"), requests)
            val (pin, password) = File(context.dataDir, "sftp-fixture").readLines()
            val account = SftpDelivery("sftp://127.0.0.1:42224/batch", "fixture", pin)
            fun plan() = requireNotNull(LocalSftpDelivery.folder(context, members.map {
                LocalSftpDelivery.review(context, it, account)
            }))
            val fresh = plan()
            assertTrue(fresh.all { it.verified == null })
            assertEquals(0, LocalSftpDelivery.sync(context, fresh, password, false, {}) { true })
            assertEquals(0, LocalSftpDelivery.sync(context, fresh.reversed(), password, true, {}) { true })
            val second = setOf(fresh.last().review.source.scope)
            assertEquals(0, LocalSftpDelivery.sync(context, fresh, password, true, {}, second + "unknown") { true })
            var live = true
            assertEquals(1, LocalSftpDelivery.sync(context, fresh, password, true, { live = false }) { live })
            assertEquals(0, LocalSftpDelivery.sync(context, fresh, password, true, {}) { true })
            val afterStop = plan()
            assertNotNull(afterStop.first().verified)
            assertNull(afterStop.last().verified)
            assertEquals(1, LocalSftpDelivery.sync(context, afterStop, password, true, {}, second) { true })
            assertEquals(2, LocalSftpDelivery.sync(context, plan(), password, true, {}) { true })
            val complete = plan()
            val davTarget = SftpDelivery("sftp://127.0.0.1:42224/fromdav", "fixture", pin)
            fun davPlan() = requireNotNull(LocalSftpDelivery.folder(context, members.map {
                LocalSftpDelivery.review(context, it, davTarget)
            }))
            val incoming = members.zip(pending).map { (source, prior) ->
                LocalSftpDelivery.FromDav(source, destination, prior) { live }
            }
            val empty = davPlan()
            live = true
            assertEquals(0, LocalSftpDelivery.davSync(context, incoming.reversed(), empty, password, true, {}) { true })
            assertEquals(0, LocalSftpDelivery.davSync(context, incoming, empty, password, false, {}) { true })
            assertEquals(11, verbs.size)
            assertEquals(1, LocalSftpDelivery.davSync(context, incoming, empty, password, true, { live = false }) { true })
            assertEquals(12, verbs.size)
            live = true
            assertEquals(0, LocalSftpDelivery.davSync(context, incoming, empty, password, true, {}) { true })
            assertEquals(2, LocalSftpDelivery.davSync(context, incoming, davPlan(), password, true, {}) { true })
            assertEquals(2, LocalSftpDelivery.davSync(context, incoming, davPlan(), password, true, {}) { true })
            assertEquals(13, verbs.size)
            val (batchDav, wire) = installedDav(context, false, mirror = true, batch = true)
            fun forward(rows: List<LocalSftpDelivery.Member> = complete, allowed: Boolean = true) =
                SftpRetrieval.relayFolder(context, rows, password, batchDav) { allowed }
            assertThrows(IllegalArgumentException::class.java) { forward(complete.reversed()) }
            assertThrows(IllegalArgumentException::class.java) { forward(afterStop) }
            assertThrows(IllegalArgumentException::class.java) { forward(allowed = false) }
            assertEquals(listOf("PROPFIND"), wire)
            assertTrue(forward().startsWith("2 of 2"))
            assertTrue(forward().startsWith("2 of 2"))
            assertEquals(listOf("PROPFIND", "PUT", "GET", "PUT", "GET", "GET", "GET"), wire)
            val siblingSource = complete.single { it.review.source.name == "One.bin" }
            val sibling = SftpDelivery("sftp://127.0.0.1:42224/sibling", "fixture", pin)
            val receipt = requireNotNull(siblingSource.verified)
            fun relaySibling(place: SftpDelivery = sibling, active: Boolean = true, sole: Boolean = true,
                             proof: LocalWebDavReceiptJournal.Pending = receipt): Boolean {
                val target = LocalSftpDelivery.review(context, siblingSource.review.source, place)
                return LocalSftpDelivery.deliver(context, target, password, sole,
                    LocalSftpDelivery.FromSftp(siblingSource.review, proof) { active }) { true }
            }
            assertFalse(relaySibling(account))
            assertFalse(relaySibling(SftpDelivery("sftp://127.0.0.1:42224/sibling", "other", pin)))
            assertFalse(relaySibling(SftpDelivery("sftp://127.0.0.1:42224/batch/sub", "fixture", pin)))
            assertFalse(relaySibling(active = false))
            assertFalse(relaySibling(sole = false))
            assertFalse(relaySibling(proof = receipt.copy(digest = "0".repeat(64))))
            assertTrue(relaySibling())
            assertFalse(relaySibling())
            fun siblingPlan() = requireNotNull(LocalSftpDelivery.folder(context, complete.map {
                LocalSftpDelivery.review(context, it.review.source, sibling)
            }))
            val targets = siblingPlan()
            fun syncSiblings(to: List<LocalSftpDelivery.Member>, sole: Boolean = true,
                             current: () -> Boolean = { true }) =
                LocalSftpDelivery.siblingSync(context, complete, to, password, sole, {}, current)
            assertEquals(0, syncSiblings(complete))
            assertEquals(0, syncSiblings(targets.reversed()))
            assertEquals(0, syncSiblings(targets, false))
            assertEquals(0, syncSiblings(targets) { false })
            assertEquals(1, targets.count { it.verified != null })
            assertEquals(2, syncSiblings(targets))
            assertEquals(0, syncSiblings(targets))
            assertEquals(2, syncSiblings(siblingPlan()))
            val copies = mutableListOf<SftpRetrieval.Copy>()
            assertEquals(0, SftpRetrieval.copyFolder(context, afterStop, password, { fail() }) { true })
            assertEquals(0, SftpRetrieval.copyFolder(context, complete.reversed(), password, { fail() }) { true })
            try {
                live = true
                assertEquals(1, SftpRetrieval.copyFolder(context, complete, password, {
                    copies.add(it)
                    live = false
                }) { live })
                assertEquals(2, SftpRetrieval.copyFolder(context, complete, password, { copies.add(it) }) { true })
                assertTrue(copies[1].recovered)
                assertEquals(copies[0].uri, copies[1].uri)
                assertNotEquals(copies[1].uri, copies[2].uri)
                members.forEachIndexed { i, file ->
                    assertArrayEquals(originals.getValue(file.name),
                        requireNotNull(context.contentResolver.openInputStream(copies[i+1].uri)).use { it.readBytes() })
                }
            } finally {
                copies.distinctBy { it.uri }.forEach { context.contentResolver.delete(it.uri, null, null) }
            }
            assertEquals(0, SftpRetrieval.copyFolder(context, complete, password, { fail() }) { true })
            assertEquals(LocalTransferState.SEEDING, engine.status(added.infoHash)?.state)
        } finally {
            engine.close()
            root.deleteRecursively()
        }
    }

    /** O094/O116: a file too large to hold goes to a server, to a second folder there, and back to Downloads. */
    @Test fun aLargeFileIsContinuedCopiedOnAndRetrieved() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = File(context.dataDir, "sftp-fixture")
        assumeTrue(fixture.isFile)
        val (pin, password) = fixture.readLines()
        val work = File(context.filesDir, "sftp-large-$process").apply { check(mkdir()) }
        val dir = File(work, "source").apply { check(mkdir()) }
        val bytes = ByteArray(9 * 1024 * 1024 + 70_001) { (it % 227 xor (it shr 12)).toByte() }
        val file = File(dir, "Large.bin").apply { writeBytes(bytes) }
        val torrent = TorrentBuilder().path(file).pieceSize(262144).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = File(work, "engine").apply { check(mkdir()) }))
        try {
            engine.start()
            val added = (engine.addStopped(torrent, dir) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(added.infoHash).outcome)
            ui.waitUntil(30000) { engine.status(added.infoHash)?.state == LocalTransferState.SEEDING }
            val source = LocalWebDavDelivery.reviewSources(engine, requireNotNull(engine.status(added.infoHash)),
                MAX_DAV_STREAM_BYTES).single()
            fun review(folder: String) = LocalSftpDelivery.review(context, source,
                SftpDelivery("sftp://127.0.0.1:42224/$folder", "fixture", pin))
            var sent = 0L
            assertThrows(IOException::class.java) {
                LocalSftpDelivery.deliver(context, review("large"), password, true, null,
                    { phase, count -> if (phase == SftpDelivery.Phase.WRITE) sent = count }) { sent < 4L * 1024 * 1024 }
            }
            val held = review("large")
            val kept = requireNotNull(LocalSftpDelivery.progress(context, held, password) { true })
            assertFalse(kept.published)
            assertTrue(kept.matched > 0)
            var reused = -1L
            assertTrue(LocalSftpDelivery.deliver(context, held, password, true, null,
                { phase, count -> if (phase == SftpDelivery.Phase.PREFIX) reused = count }) { true })
            assertEquals(kept.matched, reused)
            val delivered = review("large")
            val record = LocalSftpDelivery.history(context, delivered).single()
            assertEquals(sha256(bytes), record.digest)
            assertTrue(LocalSftpDelivery.recheck(context, delivered, record, password) { true })
            assertNull("media review never holds it", SftpRetrieval.inspect(context, delivered, record, password) { true })

            val sibling = LocalSftpDelivery.FromSftp(delivered, record) { true }
            assertTrue(LocalSftpDelivery.deliver(context, review("largecopy"), password, true, sibling) { true })
            assertEquals(record.digest, LocalSftpDelivery.history(context, review("largecopy")).single().digest)

            var received = 0L
            assertThrows(IOException::class.java) {
                SftpRetrieval.copy(context, delivered, record, password, { received = it }) { received < 3L * 1024 * 1024 }
            }
            val copy = requireNotNull(SftpRetrieval.copy(context, delivered, record, password) { true })
            try {
                assertEquals(received, copy.resumedAt)
                assertArrayEquals(bytes, context.contentResolver.openInputStream(copy.uri)!!.use { it.readBytes() })
            } finally { context.contentResolver.delete(copy.uri, null, null) }
            assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("sftp-") && it.length() >= bytes.size })
        } finally {
            engine.close()
            work.deleteRecursively()
        }
    }

    @Test fun interruptAfterTheLocalCreateReceipt() = hybrid(false)
    @Test fun resumeFromTheLocalJournalAndVerifiedHybridSource() = hybrid(true)

    // Invoked separately by the disposable OpenSSH fixture. The next ordinary test owns the verdict.
    @Test fun dieWithExclusiveHandleBeforeAcknowledgingCreate() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("chunksKillAtCreate") == "authorized")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val (pin, password) = File(context.dataDir, "sftp-fixture").readLines()
        val destination = SftpDelivery("sftp://127.0.0.1:42224/delivery/unknown", "fixture", pin)
        val journal = LocalWebDavReceiptJournal(context.noBackupFilesDir.toPath().resolve("sftp-delivery-receipts"))
        val work = context.filesDir.resolve("sftp-hybrid-fixture")
        val bytes = work.resolve("source/fixture.bin").readBytes()
        val id = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val intent = LocalWebDavReceiptJournal.Intent(work.resolve("scope").readText(),
            sha256(destination.identity().toByteArray()), "copy-$id.bin", bytes.size.toLong(), sha256(bytes))
        var handle: io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal? = null
        destination.deliver(password, id, bytes, false, { true }, object : SftpDelivery.Receipt {
            override fun beforeResume(attempt: String) = error("unexpected resume")
            override fun resumeCreated(uid: Int) = error("unexpected resume")
            override fun beforeCreate() { handle = checkNotNull(journal.tryBegin(id, intent)) }
            override fun created(uid: Int) {
                checkNotNull(handle)
                work.resolve("opened").writeText(process)
                android.os.Process.killProcess(android.os.Process.myPid())
                error("Expected process termination")
            }
        })
        fail("Missing exclusive open")
    }

    private fun hybrid(restarting: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = File(context.dataDir, "sftp-fixture")
        assumeTrue(fixture.isFile)
        val (pin, password) = fixture.readLines()
        val destination = SftpDelivery("sftp://127.0.0.1:42224/delivery", "fixture", pin)
        val journal = LocalWebDavReceiptJournal(context.noBackupFilesDir.toPath().resolve("sftp-delivery-receipts"))
        val place = sha256(destination.identity().toByteArray())
        val work = context.filesDir.resolve("sftp-hybrid-fixture")
        val dir = work.resolve("source")
        val state = work.resolve("engine-$process")
        val bytes = ByteArray(131071) { (it % 239).toByte() }
        val file = dir.resolve("fixture.bin")
        val metadata = work.resolve("reviewed.torrent")
        val witness = work.resolve("interruption")
        if (!restarting) {
            check(work.mkdir() && dir.mkdir())
            file.writeBytes(bytes)
            metadata.writeBytes(TorrentBuilder().path(file).pieceSize(16384).generate().entry().bencode())
        } else {
            assertNotEquals(process, witness.readLines().first())
            assertArrayEquals(bytes, file.readBytes())
        }
        check(state.mkdir())
        val torrent = metadata.readBytes()
        val identity = TorrentMetainfoReader.inspectV2(torrent).identity
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state)).use { engine ->
            engine.start()
            val added = (engine.addStoppedChecked(torrent, dir, identity) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
            fun source() = requireNotNull(LocalWebDavDelivery.reviewSource(engine, requireNotNull(engine.exactStatus(identity))))
            val metered = SftpDelivery("sftp://127.0.0.1:42224/metered", "fixture", pin)
            val limited = LocalSftpDelivery.review(context, source(), metered)
            checkHybridWebDav(context, source(), restarting)
            val quotaId = work.resolve("quota-id")
            if (!restarting) {
                assertNull(limited.prior)
                assertThrows(IOException::class.java) {
                    LocalSftpDelivery.send(context, limited, password, soleWriter = true) { true }
                }
                val held = LocalSftpDelivery.review(context, source(), metered)
                assertEquals(limited.id, requireNotNull(held.prior).id)
                assertFalse(held.blocked)
                assertTrue(LocalSftpDelivery.history(context, held).isEmpty())
                quotaId.writeText(limited.id)
                val original = LocalSftpDelivery.review(context, source(), destination)
                assertNull(original.prior)
                var checks = 0
                // Revoke on the second block. The transport checks authority on both sides of the native read.
                assertThrows(IOException::class.java) {
                    LocalSftpDelivery.send(context, original, password, soleWriter = true) {
                        journal.findPending(original.source.scope, place)?.etag == null || checks++ < 2
                    }
                }
                assertFalse(LocalSftpDelivery.send(context, original, password, soleWriter = true) { true })
                val pending = requireNotNull(journal.findPending(original.source.scope, place))
                assertEquals(original.id, pending.id)
                assertNotNull(pending.etag)
                val firstResume = LocalSftpDelivery.review(context, source(), destination)
                assertEquals(emptyList<String>(), firstResume.attempts)
                var wrote = 0L
                // Allow the server copy, prefix verification and first new block. Leave both partials.
                assertThrows(IOException::class.java) {
                    LocalSftpDelivery.deliver(context, firstResume, password, soleWriter = true, null,
                        { phase, count -> if (phase == SftpDelivery.Phase.WRITE) wrote = count }) { wrote == 0L }
                }
                assertEquals(16384L, wrote)
                assertEquals(1, requireNotNull(LocalSftpDelivery.attempts(context, pending)).size)
                assertFalse(LocalSftpDelivery.send(context, firstResume, password, soleWriter = true) { true })
                work.resolve("scope").writeText(original.source.scope)
                witness.writeText("$process\n${original.id}")
                return
            }
            assertEquals(quotaId.readText(), requireNotNull(limited.prior).id)
            assertFalse(limited.blocked)
            val readings = mutableMapOf<SftpDelivery.Phase, Long>()
            assertTrue(LocalSftpDelivery.deliver(context, limited, password, true, null, { phase, count ->
                assertTrue(count >= (readings[phase] ?: 0L))
                readings[phase] = count
            }) { true })
            assertEquals(bytes.size.toLong(), readings.getValue(SftpDelivery.Phase.PREFIX) + readings.getValue(SftpDelivery.Phase.WRITE))
            assertEquals(bytes.size.toLong(), readings.getValue(SftpDelivery.Phase.STAGE_CHECK))
            assertEquals(bytes.size.toLong(), readings.getValue(SftpDelivery.Phase.FINAL_CHECK))
            assertEquals(limited.id, LocalSftpDelivery.history(context, limited).single().id)
            assertNull(LocalSftpDelivery.review(context, source(), metered).prior)
            val killed = work.resolve("opened").readText()
            assertTrue(killed.isNotEmpty() && killed != process && killed != witness.readLines().first())
            val unknown = SftpDelivery("sftp://127.0.0.1:42224/delivery/unknown", "fixture", pin)
            val blocked = LocalSftpDelivery.review(context, source(), unknown)
            assertTrue(blocked.blocked)
            val pending = requireNotNull(blocked.prior)
            assertNull(pending.etag)
            assertEquals("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", pending.id)
            assertEquals(sha256(bytes), pending.digest)
            assertNull(LocalSftpDelivery.progress(context, blocked, password) { true })
            assertFalse(LocalSftpDelivery.send(context, blocked, password, soleWriter = true) { true })
            assertEquals(pending, LocalSftpDelivery.review(context, source(), unknown).prior)
            val recovery = LocalSftpDelivery.review(context, source(), destination)
            val expectedId = witness.readLines().last()
            assertEquals(expectedId, requireNotNull(recovery.prior).id)
            assertEquals(1, requireNotNull(recovery.attempts).size)
            assertFalse(LocalSftpDelivery.send(context, recovery, password, soleWriter = true) { false })
            val transfer = requireNotNull(engine.exactStatus(identity))
            ui.setContent {
                Column { LocalWebDavDeliveryEntry(transfer, { engine }, true) }
            }
            fun chooseFile(folder: String = "delivery") {
                ui.onNodeWithText("Deliver to SFTP…").performClick()
                type("address", "sftp://127.0.0.1:42224/$folder")
                type("user", "fixture")
                type("pin", pin)
                tap("Choose completed file")
                tap("fixture.bin")
            }
            // Seed a pending acknowledgement for the independently prepared final file.
            val published = SftpDelivery("sftp://127.0.0.1:42224/published", "fixture", pin)
            val finalId = "b".repeat(32)
            val intent = LocalWebDavReceiptJournal.Intent(recovery.source.scope, sha256(published.identity().toByteArray()),
                "copy-$finalId.bin", bytes.size.toLong(), sha256(bytes))
            checkNotNull(journal.tryBegin(finalId, intent)).use {
                it.append(org.json.JSONObject().put("etag", requireNotNull(recovery.prior).etag).toString())
            }
            val held = LocalSftpDelivery.review(context, source(), published)
            assertFalse(LocalSftpDelivery.confirmFinal(context, held, password) { false })
            chooseFile("published")
            type("password", password)
            tap("Check progress without uploading")
            waitText("Final file matches. Enter the password again to confirm without uploading.")
            ui.onNodeWithText("Check and resume").assertDoesNotExist()
            ui.onNodeWithText("Confirm final copy only").assertIsNotEnabled()
            type("password", password)
            tap("Confirm final copy only")
            waitText("Verified destination bytes · copy-$finalId.bin")
            ui.onNodeWithText("Close").performClick()
            ui.waitForIdle()
            assertEquals(finalId, LocalSftpDelivery.history(context, held).single().id)
            assertFalse(LocalSftpDelivery.confirmFinal(context, held, password) { true })

            chooseFile()
            type("password", password)
            tap("Confirm final copy only")
            waitText("Final copy unverified. No upload. Reopen to review the receipt.")
            ui.onNodeWithText("Close").performClick()
            ui.waitForIdle()
            assertEquals(recovery.prior, journal.findPending(recovery.source.scope, place))
            assertEquals(recovery.attempts, LocalSftpDelivery.attempts(context, requireNotNull(recovery.prior)))
            chooseFile()
            ui.onNodeWithText("Check and resume").assertIsNotEnabled()
            type("password", password)
            tap("Check progress without uploading")
            waitText("Partial file matches · 32768 of 131071 bytes. No upload.")
            assertEquals(recovery.prior, journal.findPending(recovery.source.scope, place))
            assertEquals(recovery.attempts, LocalSftpDelivery.attempts(context, requireNotNull(recovery.prior)))
            ui.onNodeWithText("Check and resume").assertIsNotEnabled()
            type("password", password)
            ui.onNodeWithText("Check and resume").assertIsNotEnabled()
            assertFalse(LocalSftpDelivery.send(context, recovery, password, soleWriter = false) { true })
            ui.onNodeWithTag("sftp.soleWriter").performScrollTo().performClick()
            tap("Check and resume")
            val confirmed = "Verified destination bytes · copy-$expectedId.bin"
            waitText(confirmed)
            ui.onNodeWithText("Close").performClick()
            ui.waitForIdle()
            chooseFile()
            tap("Review previous SFTP copies")
            tap("copy-$expectedId.bin")
            ui.onNodeWithText("Send new copy").assertDoesNotExist()
            type("password", password)
            tap("Check saved copy only")
            waitText(confirmed)
            ui.onNodeWithText("Close").performClick()
            ui.waitForIdle()
            assertNull(LocalSftpDelivery.progress(context, recovery, password) { true })
            assertFalse(LocalSftpDelivery.send(context, recovery, password, soleWriter = true) { true })
            assertNull(journal.findPending(recovery.source.scope, place))
            val verified = journal.verified(recovery.source.scope, place).single()
            assertEquals(expectedId, verified.id)
            assertEquals(sha256(bytes), verified.digest)
            var saved = 0L
            assertThrows(IOException::class.java) {
                SftpRetrieval.copy(context, recovery, verified, password, { saved = it }) { saved == 0L }
            }
            assertTrue(saved in 1L until bytes.size.toLong())
            val refreshed = LocalSftpDelivery.review(context, source(), destination)
            assertNull(SftpRetrieval.copy(context, refreshed, verified.copy(digest = "f".repeat(64)), password) { true })
            val cache = requireNotNull(RetrievalCheckpoint.sftp(context, refreshed, verified))
            val offered = requireNotNull(cache.review { true })
            assertEquals(saved, offered.size)
            assertFalse(cache.discard(offered) { false })
            var checks = 0
            assertFalse(cache.discard(offered) { ++checks < 5 })
            assertEquals(5, checks)
            assertEquals(saved, requireNotNull(cache.review { true }).size)
            val stage = java.io.File(context.cacheDir,
                "sftp-${RetrievalCheckpoint.sftpId(verified, requireNotNull(LocalSftpDelivery.owner(verified)))}.part")
            val heldCheckpoint = java.io.File(context.cacheDir, stage.name + ".held-fixture")
            android.system.Os.rename(stage.path, heldCheckpoint.path)
            try {
                android.system.Os.symlink(heldCheckpoint.path, stage.path)
                assertNull(cache.review { true })
                assertFalse(cache.discard(offered) { true })
                assertEquals(saved, heldCheckpoint.length())
            } finally {
                stage.delete()
                android.system.Os.rename(heldCheckpoint.path, stage.path)
            }
            java.io.RandomAccessFile(stage, "rw").use { val changed = it.read() xor 255; it.seek(0); it.write(changed) }
            assertFalse(cache.discard(offered) { true })
            assertTrue(cache.discard(requireNotNull(cache.review { true })) { true })
            assertFalse(stage.exists())
            assertNull(cache.review { true })
            saved = 0L
            assertThrows(IOException::class.java) {
                SftpRetrieval.copy(context, refreshed, verified, password, { saved = it }) { saved == 0L }
            }
            assertTrue(saved in 1L until bytes.size.toLong())
            val copy = requireNotNull(SftpRetrieval.copy(context, refreshed, verified, password) { true })
            try {
                assertEquals(saved, copy.resumedAt)
                assertFalse(copy.recovered)
                assertArrayEquals(bytes, context.contentResolver.openInputStream(copy.uri)!!.use { it.readBytes() })
                val recovered = requireNotNull(SftpRetrieval.copy(context, refreshed, verified, password) { true })
                assertTrue(recovered.recovered)
                assertEquals(copy.uri, recovered.uri)
            } finally {
                context.contentResolver.delete(copy.uri, null, null)
            }
            assertNull(SftpRetrieval.copy(context, refreshed, verified, password) { true })
            val (mirror, requests) = installedDav(context, false, mirror = true)
            fun relay(record: LocalWebDavReceiptJournal.Pending = verified) =
                SftpRetrieval.relay(context, refreshed, record, password, mirror) { true }
            assertTrue(relay(verified.copy(digest = "0".repeat(64))) is LocalWebDavDelivery.Outcome.Refused)
            var checkpoint = 0L
            assertThrows(IOException::class.java) {
                SftpRetrieval.relay(context, refreshed, verified, password, mirror, { checkpoint = it }) { checkpoint == 0L }
            }
            assertTrue(checkpoint in 1L until bytes.size.toLong())
            assertEquals(listOf("PROPFIND"), requests)
            var firstOffset = 0L
            val lost = SftpRetrieval.relay(context, refreshed, verified, password, mirror,
                { if (firstOffset == 0L) firstOffset = it }) { true }
            assertTrue(firstOffset > checkpoint)
            assertTrue(lost is LocalWebDavDelivery.Outcome.Held)
            assertTrue(relay() is LocalWebDavDelivery.Outcome.Refused)
            val davPending = requireNotNull(LocalWebDavReceiptJournal(context).findPending(refreshed.source.scope, mirror.place.scope))
            assertEquals(verified.digest, davPending.digest)
            assertTrue(LocalWebDavDelivery.checkPrior(context, refreshed.source, mirror.owner, mirror, davPending) { true }
                is LocalWebDavDelivery.Outcome.Verified)
            assertTrue(relay() is LocalWebDavDelivery.Outcome.Refused)
            assertEquals(listOf("PROPFIND", "PUT", "GET"), requests)
            val reverse = SftpDelivery("sftp://127.0.0.1:42224/reverse", "fixture", pin)
            for (alias in listOf("HOST.example", "host.example.", "127.1", "2130706433", "127.0.0.01")) {
                val candidate = runCatching { SftpDelivery("sftp://$alias/reverse", "fixture", pin) }.getOrNull()
                assertFalse(candidate?.relayDestination() == true)
            }
            assertTrue(SftpDelivery("sftp://host.example/reverse", "fixture", pin).relayDestination())
            val davRecord = LocalWebDavReceiptJournal(context).verified(refreshed.source.scope, mirror.place.scope).single()
            fun reverseCopy(row: LocalWebDavReceiptJournal.Pending = davRecord, allowed: Boolean = true, sole: Boolean = true): Boolean {
                val destinationReview = LocalSftpDelivery.review(context, refreshed.source, reverse)
                val input = LocalSftpDelivery.FromDav(refreshed.source, mirror, row) { allowed }
                return LocalSftpDelivery.deliver(context, destinationReview, password, sole, input) { true }
            }
            assertFalse(reverseCopy(davRecord.copy(digest = "0".repeat(64))))
            assertFalse(reverseCopy(allowed = false))
            assertFalse(reverseCopy(sole = false))
            assertEquals(3, requests.size)
            assertTrue(reverseCopy())
            assertFalse(reverseCopy())
            assertEquals(listOf("PROPFIND", "PUT", "GET", "GET"), requests)
            assertNull(SftpRetrieval.inspect(context, refreshed, verified.copy(digest = "f".repeat(64)), password) { true })
            assertNull(SftpRetrieval.inspect(context, refreshed, verified, password) { false })
            val overSsh = requireNotNull(verifiedMediaSnapshot(verified, { true }) {
                SftpRetrieval.inspect(context, refreshed, verified, password) { true }
            })
            assertArrayEquals(bytes, overSsh.read(0, bytes.size))
            val overDav = requireNotNull(verifiedMediaSnapshot(davRecord, { true }) {
                mirror.owner.retrieve(mirror, davRecord.name, davRecord.size, davRecord.digest, davRecord.etag) { true }
            })
            assertArrayEquals(bytes, overDav.read(0, bytes.size))
            assertEquals(listOf("PROPFIND", "PUT", "GET", "GET", "GET"), requests)
            val reverseReview = LocalSftpDelivery.review(context, refreshed.source, reverse)
            assertEquals(davRecord.digest, LocalSftpDelivery.history(context, reverseReview).single().digest)
            assertArrayEquals(bytes, file.readBytes())
        }
        assertTrue(work.deleteRecursively())
    }
}
