package io.github.gamesbyian.chunks

import android.app.job.JobScheduler
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.discovery.DiscoveryRuntime
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalWatchedFolderTest {
    @get:Rule val temp = TemporaryFolder()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun timerRechecksTheDocumentAndHandsOffOnceToRealStoppedAdd() = runBlocking {
        val root = temp.newFolder()
        val target = temp.newFolder().canonicalFile
        val folder = TestTreeProvider.install(root)
        val store = LocalWatchedFolder(context)
        assertTrue(store.choose(folder))
        fun torrent(value: Byte): ByteArray {
            val file = TorrentMetainfoBuilder.Entry(listOf("clip"), 3) { byteArrayOf(value, 2, 3).inputStream() }
            return TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("clip", listOf(file))).torrent
        }
        val bytes = torrent(1)
        val document = File(root, "Clip.torrent").apply { writeBytes(bytes) }
        val entry = (store.scan(folder) as LocalWatchedFolder.Scan.Listed).files.single()
        for (flag in listOf("i1e", "i2e", "1:x")) {
            val flagged = bytes.copyOf(bytes.size - 2) + ("7:private" + flag + "ee").encodeToByteArray()
            document.writeBytes(flagged)
            val changed = (store.scan(folder) as LocalWatchedFolder.Scan.Listed).files.single()
            assertNull(store.review(folder, changed)?.readOnlyReview?.watchedOrigin)
        }
        document.writeBytes(bytes)
        val draft = requireNotNull(store.review(folder, entry)?.readOnlyReview)
        assertNull(draft.originalDocument)
        fun timer() = WatchedAddSchedule(draft, target, 100L)
        suspend fun refusal(schedule: WatchedAddSchedule, time: Long = 100L, active: Boolean = true) {
            assertFalse(schedule.dispatch(store, { time }, { active }, { true }) { error("unexpected submission") })
        }
        val requirements = LocalTransferConditions(requireCharging = true, requireUnmetered = true, requireWifi = true)
        var device = DeviceTransferConditions(true, null, false, 60)
        fun constrained() = WatchedAddSchedule(draft, target, 100L, requirements) { device }
        val denied = constrained()
        assertEquals(1L, denied.remaining(99L))
        assertEquals(0L, denied.remaining(101L))
        refusal(denied)
        assertEquals(listOf("an unmetered connection", "charging"), denied.unmet)
        device = DeviceTransferConditions(true, true, true, 60)
        refusal(denied)
        refusal(timer().also { it.cancel() })
        refusal(timer(), 30101)
        refusal(timer(), active = false)
        assertFalse(timer().dispatch(store, { 100L }, { true }, { false }) { error("read revoked") })
        val replaced = timer()
        document.writeBytes(torrent(4).also { assertEquals(bytes.size, it.size) })
        refusal(replaced)
        document.writeBytes(bytes)
        refusal(replaced)
        val collision = File(target, "clip").apply { writeText("existing") }
        refusal(timer())
        assertEquals("existing", collision.readText())
        assertTrue(collision.delete())
        val monday = java.time.Instant.parse("2026-12-14T23:59:00Z")
        val window = LocalActivityWindow(java.time.ZoneId.of("UTC"), setOf(java.time.DayOfWeek.MONDAY),
            java.time.LocalTime.of(22, 0), java.time.LocalTime.of(1, 0))
        val battery = requirements.copy(minimumBatteryPercent = 50, activityWindow = window)
        var instant = monday
        val closedDuringReview = WatchedAddSchedule(draft, target, 100L, battery, true,
            waitForNextSample = { _, _ -> error("first sample should pass") },
            wallClock = { instant.also { instant = monday.plusSeconds(3660) } }) { device }
        refusal(closedDuringReview)
        assertEquals(listOf("the Local activity window"), closedDuringReview.unmet)
        instant = monday
        val closedOnMain = WatchedAddSchedule(draft, target, 100L, battery,
            wallClock = { instant.also { instant = monday.plusSeconds(3660) } }) { device }
        refusal(closedOnMain)
        assertEquals(listOf("the Local activity window"), closedOnMain.unmet)
        var tick = 100L
        var samples = 0
        fun waiting(wait: (Long) -> Unit, read: () -> Int?) = WatchedAddSchedule(
            draft, target, 100L, battery, true, waitForNextSample = { left, missing ->
                assertEquals(listOf("battery at 50% or higher"), missing)
                wait(left)
            }, wallClock = { monday.plusSeconds(120) }) {
            samples++
            device.copy(batteryPercent = read())
        }
        suspend fun held(schedule: WatchedAddSchedule) {
            assertFalse(schedule.dispatch(store, { tick }, { true }, { true }) { error("unexpected submission") })
            refusal(schedule)
        }
        val expired = waiting({ left -> tick += left + 1L }) { null }
        held(expired)
        assertEquals(1, samples)
        tick = 100L
        lateinit var cancelled: WatchedAddSchedule
        cancelled = waiting({ cancelled.cancel() }) { 49 }
        held(cancelled)
        var percent = 50
        val dropped = waiting({ error("must not wait after document review") }) { percent-- }
        held(dropped)
        assertEquals(listOf("battery at 50% or higher"), dropped.unmet)
        val changed = waiting({
            document.writeBytes(torrent(4))
            tick += 10_000L
            percent = 50
        }) { percent }
        held(changed)
        document.writeBytes(bytes)
        tick = 100L
        percent = 49
        DesktopLibtorrent.ensureLoaded()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            engine.start()
            val scheduled = waiting({ left ->
                assertEquals(300_000L, left)
                tick += 10_000L
                percent = 50
            }) { percent }
            refusal(scheduled, 99)
            assertTrue(scheduled.dispatch(store, { tick }, { true }, { true }) {
                val place = LocalDownloadPlace(LocalPlaceKind.APP_STORAGE, target, "Local", "Test")
                val intent = LocalUniversalAddAdapter.torrentIntent(draft, place, "", false, false)
                val result = runBlocking {
                    LocalAddExecution.torrent(engine, requireNotNull(intent.source.metainfoForSubmission()),
                        target, skipsRequested = false, reviewedSkips = { null }, startNow = false)
                }
                assertTrue(result.added is LocalAddResult.AddedStopped)
            })
            assertEquals(10_100L, tick)
            refusal(scheduled)
            assertEquals(draft.preview.expectedHash, engine.list().single().infoHash)
            assertTrue(engine.list().single().stopped)
        } finally {
            engine.close()
        }
        assertTrue(store.forget())
        refusal(timer())
        assertTrue(store.choose(folder))
        refusal(timer())
        assertArrayEquals(bytes, document.readBytes())
    }

    @Config(sdk = [35], shadows = [io.github.gamesbyian.chunks.engine.ResumeHostOsShadow::class])
    @org.robolectric.annotation.SQLiteMode(org.robolectric.annotation.SQLiteMode.Mode.NATIVE)
    @Test fun folderSchedulePreservesNativeMembersAndRefusesNestedOrOccupiedPaths() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder()
        val folder = TestTreeProvider.install(root)
        val store = LocalWatchedFolder(context)
        assertTrue(store.choose(folder))
        val document = File(root, "Album.torrent")
        for (mode in listOf("v1", "v2", "hybrid")) {
            val target = temp.newFolder().canonicalFile
            suspend fun review(other: List<String>): PendingLocalAdd {
                fun member(path: List<String>, count: Int) = TorrentMetainfoBuilder.Entry(path, count.toLong()) {
                    ByteArray(count) { it.toByte() }.inputStream()
                }
                val request = TorrentMetainfoBuilder.Request("Album",
                    listOf(member(listOf("one.bin"), 17), member(other, 31)), hybrid = mode == "hybrid")
                document.writeBytes(TorrentMetainfoBuilder.buildForShare(request, v2Only = mode == "v2").torrent)
                val entry = (store.scan(folder) as LocalWatchedFolder.Scan.Listed).files.single()
                return requireNotNull(store.review(folder, entry)).review(context.contentResolver, localSelected = true)
            }
            assertNull(review(listOf("nested", "two.bin")).watchedOrigin)
            val draft = review(listOf("two.bin"))
            val bytes = document.readBytes()
            assertTrue(mode, draft.watchedOrigin != null)
            val occupied = temp.newFolder().canonicalFile
            val existing = File(occupied, "Album").apply { mkdir() }
            val bystander = File(existing, "unrelated").apply { writeText("untouched") }
            assertFalse(WatchedAddSchedule(draft, occupied, 10L).dispatch(store, { 10L }, { true }, { true }) {
                error("Existing root must not be adopted")
            })
            assertEquals("untouched", bystander.readText())
            val late = temp.newFolder().canonicalFile
            assertTrue(WatchedAddSchedule(draft, late, 10L).dispatch(store, { 10L }, { true }, { true }) {
                assertFalse(WatchedAddSchedule.destinationClear(late, target, draft.preview.name))
                assertTrue(File(late, draft.preview.name).mkdir())
                assertFalse(WatchedAddSchedule.destinationClear(late, late, draft.preview.name))
            })
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder())).use { engine ->
                engine.start()
                val timer = WatchedAddSchedule(draft, target, 10L)
                assertTrue(mode, timer.dispatch(store, { 10L }, { true }, { true }) {
                    val place = LocalDownloadPlace(LocalPlaceKind.APP_STORAGE, target, "Local", "Test")
                    val intent = LocalUniversalAddAdapter.torrentIntent(draft, place, "", false, false)
                    val result = runBlocking {
                        LocalAddExecution.torrent(engine, requireNotNull(intent.source.metainfoForSubmission()),
                            target, false, { null }, false, reviewedFileIdentity = intent.source.reviewedIdentity)
                    }
                    assertTrue(mode, result.added is LocalAddResult.AddedStopped)
                })
                val row = engine.list().single()
                assertTrue(row.stopped)
                assertEquals(draft.preview.identity.legacyLocator(), row.infoHash)
                if (mode != "v1") assertEquals(draft.preview.identity, row.verifiedV2Identity)
                val files = requireNotNull(engine.readFilePriorities(row.infoHash, 32))
                assertEquals(mapOf("Album/one.bin" to 17L, "Album/two.bin" to 31L), files.associate { it.path to it.sizeBytes })
                assertTrue(files.all { it.wanted })
                assertArrayEquals(bytes, document.readBytes())
                assertFalse(timer.dispatch(store, { 10L }, { true }, { true }) { error("No replay") })
            }
        }
    }

    @Config(sdk = [35], shadows = [io.github.gamesbyian.chunks.engine.ResumeHostOsShadow::class])
    @org.robolectric.annotation.SQLiteMode(org.robolectric.annotation.SQLiteMode.Mode.NATIVE)
    @Test fun scheduledSingleFileKeepsEveryReviewedDigestAndRejectsWebSeedsAndSubstitution() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder()
        val folder = TestTreeProvider.install(root)
        val store = LocalWatchedFolder(context)
        assertTrue(store.choose(folder))
        val document = File(root, "Clip.torrent")
        for (pure in listOf(true, false)) {
            val target = temp.newFolder().canonicalFile
            fun torrent(value: Byte, mirrors: List<String> = emptyList()): ByteArray {
                val file = TorrentMetainfoBuilder.Entry(listOf("clip"), 3) { byteArrayOf(value, 2, 3).inputStream() }
                return TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request(
                    "clip", listOf(file), hybrid = !pure, webSeeds = mirrors), v2Only = pure).torrent
            }
            suspend fun review(): PendingLocalAdd {
                val entry = (store.scan(folder) as LocalWatchedFolder.Scan.Listed).files.single()
                return requireNotNull(store.review(folder, entry)).review(context.contentResolver, localSelected = true)
            }
            document.writeBytes(torrent(1, listOf("https://mirror.example/clip")))
            assertNull(review().watchedOrigin)
            val bytes = torrent(1)
            document.writeBytes(bytes)
            val old = WatchedAddSchedule(review(), target, 10L)
            document.writeBytes(torrent(2))
            assertFalse(old.dispatch(store, { 10L }, { true }, { true }) { error("Changed document") })
            document.writeBytes(bytes)
            val draft = review()
            val timer = WatchedAddSchedule(draft, target, 10L)
            val engine = LocalTorrentEngine(LocalEngineConfig(
                listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder()))
            try {
                engine.start()
                assertTrue(timer.dispatch(store, { 10L }, { true }, { true }) {
                    val place = LocalDownloadPlace(LocalPlaceKind.APP_STORAGE, target, "Local", "Test")
                    val intent = LocalUniversalAddAdapter.torrentIntent(draft, place, "", false, false)
                    val result = runBlocking {
                        LocalAddExecution.torrent(engine, requireNotNull(intent.source.metainfoForSubmission()),
                            target, false, { null }, false, reviewedFileIdentity = intent.source.reviewedIdentity)
                    }
                    assertTrue(result.added is LocalAddResult.AddedStopped)
                })
                val registered = engine.list().single()
                assertTrue(registered.stopped)
                assertEquals(TorrentMetainfoReader.inspectV2(bytes).identity, registered.verifiedV2Identity)
                assertArrayEquals(bytes, document.readBytes())
            } finally {
                engine.close()
            }
        }
    }

    @Test fun scheduledV2ArrivalNeedsTheCurrentFolderAndExplicitLocalReview() = runBlocking<Unit> {
        val root = temp.newFolder()
        val folder = TestTreeProvider.install(root)
        val store = LocalWatchedFolder(context)
        assertTrue(store.choose(folder))
        assertTrue(store.setBackground(folder, true))
        store.checkInBackground { true }
        val payload = byteArrayOf(1, 2, 3)
        val file = TorrentMetainfoBuilder.Entry(listOf("clip"), 3) { payload.inputStream() }
        val bytes = TorrentMetainfoBuilder.buildForShare(
            TorrentMetainfoBuilder.Request("clip", listOf(file)), v2Only = true).torrent
        val document = File(root, "Clip.torrent").apply { writeBytes(bytes) }
        store.checkInBackground { true }
        val reopened = LocalWatchedFolder(context)
        val entry = (reopened.scan(folder) as LocalWatchedFolder.Scan.Listed).pending.single()
        val source = requireNotNull(reopened.review(folder, entry))
        assertTrue(runCatching { source.review(context.contentResolver, localSelected = false) }
            .exceptionOrNull() is IllegalArgumentException)
        val draft = source.review(context.contentResolver, localSelected = true)
        assertNull(draft.originalDocument)
        assertNull(draft.preview.infoHashV1)
        val intent = LocalUniversalAddAdapter.torrentIntent(draft,
            LocalDownloadPlace(LocalPlaceKind.APP_STORAGE, temp.newFolder(), "Local", "Test"), "", false, false)
        assertEquals(TorrentMetainfoReader.inspectV2(bytes).identity, intent.source.reviewedIdentity)
        assertArrayEquals(bytes, intent.source.metainfoForSubmission())
        assertTrue(reopened.forget())
        assertTrue(reopened.choose(folder))
        assertNull(reopened.review(folder, entry))
        assertArrayEquals(bytes, document.readBytes())
    }

    @Test fun savedReadGrantListsImmediateCandidatesWhileDiscoveryIsOff() = runBlocking<Unit> {
        val root = temp.newFolder()
        val bytes = ("d4:infod6:lengthi5e4:name11:fixture.bin" +
            "12:piece lengthi16384e6:pieces20:01234567890123456789ee").toByteArray()
        val document = File(root, "Fixture.TORRENT").apply { writeBytes(bytes) }
        File(root, "Notes.txt").writeText("ignore")
        File(root, "Nested").apply { mkdir() }.resolve("Child.torrent").writeText("ignore")
        val folder = TestTreeProvider.install(root)
        val store = LocalWatchedFolder(context)
        DiscoveryRuntime.gate(context).setEnabled(false)

        assertEquals(LocalWatchedFolder.Scan.Unavailable, store.scan(folder))
        assertTrue(store.choose(folder))
        val saved = LocalWatchedFolder(context)
        assertEquals(folder, saved.selected())
        assertTrue(context.contentResolver.persistedUriPermissions.single { it.uri == folder }.isReadPermission)
        assertFalse(context.contentResolver.persistedUriPermissions.single { it.uri == folder }.isWritePermission)
        val listed = saved.scan(folder) as LocalWatchedFolder.Scan.Listed
        val item = listed.files.single()
        assertEquals(document.name, item.name)
        val source = requireNotNull(saved.review(folder, item))
        assertEquals(item.uri, source.uri)
        assertNull("Watched-folder review must carry no cleanup authority",
            source.review(context.contentResolver).originalDocument)
        assertArrayEquals(bytes, source.review(context.contentResolver).bytes)
        assertArrayEquals(bytes, document.readBytes())

        context.contentResolver.releasePersistableUriPermission(folder, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertEquals(LocalWatchedFolder.Scan.Unavailable, saved.scan(folder))
        assertNull(saved.review(folder, item))
    }

    @Test fun disclosureIsBoundedAndChangedOrForgottenCandidatesCannotOpenAdd() = runBlocking<Unit> {
        val root = temp.newFolder()
        repeat(30) { File(root, "%02d.torrent".format(it)).writeText("before") }
        val folder = TestTreeProvider.install(root)
        val store = LocalWatchedFolder(context)
        assertTrue(store.choose(folder))

        val scan = store.scan(folder) as LocalWatchedFolder.Scan.Listed
        assertTrue(scan.truncated)
        assertEquals(LocalWatchedFolder.MAX_MATCHES, scan.files.size)
        File(root, scan.files.first().name).writeText("changed")
        assertNull(store.review(folder, scan.files.first()))

        assertTrue(store.forget())
        assertNull(LocalWatchedFolder(context).selected())
        assertNull(store.review(folder, scan.files.last()))
        assertFalse(AndroidTreeReadGrants.hasRead(context, folder))
        assertEquals(30, root.listFiles()!!.size)
    }

    @Test fun forgetKeepsAnExactTreeReferencedByRemotePathMapping() {
        val folder = TestTreeProvider.install(temp.newFolder())
        val store = LocalWatchedFolder(context)
        val remote = RemotePathRuleStore(context)
        val rule = RemotePathRule("/payload", folder.toString(), RemotePathRule.Proof("a".repeat(40), 2, 1, 1))
        assertTrue(store.choose(folder))
        assertTrue(remote.add("client", rule))
        assertTrue(store.forget())
        assertTrue(AndroidTreeReadGrants.hasRead(context, folder))
        assertTrue(remote.remove("client", rule.remoteRoot))
        AndroidTreeReadGrants.releaseUnused(context, folder)
        assertFalse(AndroidTreeReadGrants.hasRead(context, folder))
    }

    @Test fun backgroundCheckRequiresOptInAndBaselinesBeforeCountingNewDocuments() = runBlocking<Unit> {
        val root = temp.newFolder()
        val existing = File(root, "Existing.torrent").apply { writeText("existing") }
        val folder = TestTreeProvider.install(root)
        val store = LocalWatchedFolder(context)
        val scheduler = context.getSystemService(JobScheduler::class.java)
        DiscoveryRuntime.gate(context).setEnabled(false)
        assertTrue(store.choose(folder))
        assertTrue(LocalWatchedFolderBackground.sync(context, store))
        assertNull(scheduler.getPendingJob(LocalWatchedFolderBackground.JOB_ID))
        store.checkInBackground { error("A disabled watch must not check the folder") }

        assertTrue(store.setBackground(folder, true))
        assertFalse("Opening the panel must not create a missing job", LocalWatchedFolderBackground.sync(context, store))
        assertTrue(LocalWatchedFolderBackground.sync(context, store, scheduleIfMissing = true))
        val job = requireNotNull(scheduler.getPendingJob(LocalWatchedFolderBackground.JOB_ID))
        assertTrue(job.isPeriodic)
        assertTrue(job.isPersisted)
        assertEquals(60 * 60_000L, job.intervalMillis)
        store.checkInBackground { true }
        assertEquals(LocalWatchedFolder.BackgroundStatus(true, 0, true), store.backgroundStatus(folder))

        val added = File(root, "New.torrent").apply { writeText("new document") }
        val reopened = LocalWatchedFolder(context)
        reopened.checkInBackground { true }
        assertEquals(LocalWatchedFolder.BackgroundStatus(true, 1, true), reopened.backgroundStatus(folder))
        reopened.checkInBackground { true }
        assertEquals(1, reopened.backgroundStatus(folder).waiting)
        val displayed = reopened.scan(folder) as LocalWatchedFolder.Scan.Listed
        val pending = displayed.pending.single()
        assertEquals("New.torrent", pending.name)
        assertFalse(reopened.markSeen(folder, displayed, displayed.files.first { it != pending }))
        assertEquals(1, reopened.backgroundStatus(folder).waiting)
        File(root, "Later.torrent").writeText("later")
        reopened.checkInBackground { true }
        assertTrue(reopened.markSeen(folder, displayed, pending))
        assertFalse(reopened.markSeen(folder, displayed, pending))
        val remaining = reopened.scan(folder) as LocalWatchedFolder.Scan.Listed
        assertEquals("Later.torrent", remaining.pending.single().name)
        assertTrue(reopened.markSeen(folder, remaining, remaining.pending.single()))
        reopened.checkInBackground { true }
        assertEquals(0, reopened.backgroundStatus(folder).waiting)
        assertEquals("existing", existing.readText())
        assertEquals("new document", added.readText())

        assertTrue(reopened.setBackground(folder, false))
        assertTrue(LocalWatchedFolderBackground.sync(context, reopened))
        assertNull(scheduler.getPendingJob(LocalWatchedFolderBackground.JOB_ID))
        assertTrue(AndroidTreeReadGrants.hasRead(context, folder))
    }

    @Test fun failedBackgroundEnableCannotReadOrBecomeEnabledThroughAnotherSavedEdit() = runBlocking<Unit> {
        val root = temp.newFolder()
        var reads = 0
        val folder = TestTreeProvider.install(root, afterRootRead = { reads++ })
        val backing = context.getSharedPreferences(LocalWatchedFolder.PREFS, Context.MODE_PRIVATE)
        val prefs = FaultingPreferences(backing)
        val store = LocalWatchedFolder(context, prefs)
        val scheduler = context.getSystemService(JobScheduler::class.java)
        assertTrue(store.choose(folder))

        prefs.rejectCommit = true
        assertFalse(store.setBackground(folder, true))
        assertTrue("The failed commit exposed its tentative setting in the preference cache", backing.getBoolean("check_in_background", false))
        assertFalse(store.backgroundStatus(folder).enabled)
        assertTrue(LocalWatchedFolderBackground.sync(context, store, scheduleIfMissing = true))
        assertNull(scheduler.getPendingJob(LocalWatchedFolderBackground.JOB_ID))
        store.checkInBackground { error("A failed opt-in is not authority to inspect the folder") }
        assertEquals(0, reads)

        prefs.rejectCommit = false
        assertTrue(store.choose(folder))
        assertFalse(backing.getBoolean("check_in_background", false))
        assertFalse(LocalWatchedFolder(context).backgroundStatus(folder).enabled)
        assertTrue(store.setBackground(folder, true))
        assertTrue(LocalWatchedFolderBackground.sync(context, store, scheduleIfMissing = true))
        store.checkInBackground { true }
        assertEquals(1, reads)
    }

    @Test fun aFailedOptOutCancelsTheJobAndAColdEnabledSettingDoesNotRecreateIt() {
        val folder = TestTreeProvider.install(temp.newFolder())
        val backing = context.getSharedPreferences(LocalWatchedFolder.PREFS, Context.MODE_PRIVATE)
        val prefs = FaultingPreferences(backing)
        val store = LocalWatchedFolder(context, prefs)
        val scheduler = context.getSystemService(JobScheduler::class.java)
        assertTrue(store.choose(folder))
        assertTrue(store.setBackground(folder, true))
        assertTrue(LocalWatchedFolderBackground.sync(context, store, scheduleIfMissing = true))
        assertTrue(scheduler.getPendingJob(LocalWatchedFolderBackground.JOB_ID) != null)

        prefs.rejectCommit = true
        assertFalse(store.setBackground(folder, false))
        assertFalse(store.backgroundStatus(folder).enabled)
        assertNull(scheduler.getPendingJob(LocalWatchedFolderBackground.JOB_ID))
        // A cold process can still see the last confirmed enable if the disable never reached disk.
        assertTrue(backing.edit().putBoolean("check_in_background", true).commit())
        val reopened = LocalWatchedFolder(context)
        assertTrue(reopened.backgroundStatus(folder).enabled)
        assertFalse(LocalWatchedFolderBackground.sync(context, reopened))
        assertNull(scheduler.getPendingJob(LocalWatchedFolderBackground.JOB_ID))
    }

    private class FaultingPreferences(private val backing: SharedPreferences) : SharedPreferences by backing {
        var rejectCommit = false

        override fun edit(): SharedPreferences.Editor {
            val editor = backing.edit()
            return object : SharedPreferences.Editor by editor {
                override fun putString(key: String, value: String?) = also { editor.putString(key, value) }
                override fun putBoolean(key: String, value: Boolean) = also { editor.putBoolean(key, value) }
                override fun remove(key: String) = also { editor.remove(key) }
                override fun commit() = editor.commit() && !rejectCommit
            }
        }
    }

    @Test fun incompleteAndRevokedChecksCannotEstablishOrReplaceTheBaseline() = runBlocking<Unit> {
        val root = temp.newFolder()
        repeat(30) { File(root, "$it.torrent").writeText("candidate") }
        val folder = TestTreeProvider.install(root)
        val store = LocalWatchedFolder(context)
        assertTrue(store.choose(folder))
        assertTrue(store.setBackground(folder, true))
        store.checkInBackground { true }
        assertEquals(LocalWatchedFolder.BackgroundStatus(true, 0, false), store.backgroundStatus(folder))

        root.listFiles()!!.forEach { assertTrue(it.delete()) }
        File(root, "Baseline.torrent").writeText("candidate")
        var checks = 0
        store.checkInBackground { ++checks == 1 }
        assertEquals(LocalWatchedFolder.BackgroundStatus(true, 0, false), store.backgroundStatus(folder))
        store.checkInBackground { true }
        assertEquals(LocalWatchedFolder.BackgroundStatus(true, 0, true), store.backgroundStatus(folder))
        assertTrue(store.forget())
        assertFalse(store.backgroundStatus(folder).enabled)
        assertFalse(AndroidTreeReadGrants.hasRead(context, folder))
    }

    @Test fun stoppingTheBackgroundCheckAfterRootReadPreventsChildrenQuery() = runBlocking<Unit> {
        var active = true
        var childQueries = 0
        val folder = TestTreeProvider.install(temp.newFolder(),
            afterRootRead = { active = false }, onChildrenQuery = { childQueries++ })
        val store = LocalWatchedFolder(context)
        assertTrue(store.choose(folder))
        assertTrue(store.setBackground(folder, true))
        store.checkInBackground { active }
        assertFalse(active)
        assertEquals(0, childQueries)
        assertEquals(LocalWatchedFolder.BackgroundStatus(true, 0, null), store.backgroundStatus(folder))
    }

    @Test fun cancellingABackgroundReadRetiresItWhileTheProviderStillHoldsTheRoot() = runBlocking<Unit> {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val children = AtomicInteger()
        val folder = TestTreeProvider.install(temp.newFolder(), afterRootRead = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }, onChildrenQuery = { children.incrementAndGet() })
        val store = LocalWatchedFolder(context)
        assertTrue(store.choose(folder))
        assertTrue(store.setBackground(folder, true))
        val check = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { store.checkInBackground { true } }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            withTimeout(2_000) { check.cancelAndJoin() }
            assertEquals(0, children.get())
            assertEquals(LocalWatchedFolder.BackgroundStatus(true, 0, null), store.backgroundStatus(folder))
        } finally {
            release.countDown()
        }
    }

    @Test fun switchingOffAfterAdmissionPreventsEvenTheRootQuery() = runBlocking<Unit> {
        var rootQueries = 0
        val folder = TestTreeProvider.install(temp.newFolder(), afterRootRead = { rootQueries++ })
        val store = LocalWatchedFolder(context)
        assertTrue(store.choose(folder))
        assertTrue(store.setBackground(folder, true))
        var checks = 0
        store.checkInBackground {
            if (++checks == 2) assertTrue(store.setBackground(folder, false))
            true
        }
        assertTrue(checks >= 2)
        assertEquals(0, rootQueries)
        assertFalse(store.backgroundStatus(folder).enabled)
    }
}
