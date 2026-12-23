package io.github.gamesbyian.chunks

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class LocalSpaceHoldServiceInstrumentedTest {
    @Test fun unansweredRequestsHoldOneExactNativeRegistration() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("chunksSpaceHold") == "1")
        val temp = org.junit.rules.TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
        temp.create()
        try {
            io.github.gamesbyian.chunks.engine.StalledPeerFixture.exercise(temp)
        } finally { temp.delete() }
    }

    @Test fun realVolumeFloorHoldsOnlyTheIncompleteJobAndKeepsTheExplicitResume() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("The isolated installed lifecycle lane explicitly opts in",
            InstrumentationRegistry.getArguments().getString("chunksSpaceHold") == "1")
        val context = instrumentation.targetContext
        assertTrue("Use the disposable Android emulator for this service test",
            Build.HARDWARE in setOf("ranchu", "goldfish"))
        val store = LocalSpaceGuardStore(context)
        val previous = store.read()
        assertFalse("The fixture requires the default disabled guard", previous.settings.enabled)
        assertTrue("The fixture requires an empty guard journal", previous.marks.isEmpty())
        val engine = LocalEngineHolder.get(context)
        assertEquals("The fixture must own the entire Local inventory", emptyList<String>(),
            engine.completeIdentityInventory())
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }

        val notifications = context.getSystemService(NotificationManager::class.java)
        val work = Files.createTempDirectory(context.cacheDir.toPath(), "local-space-hold-").toFile()
        val hashes = ArrayList<String>()
        var testFailure: Throwable? = null
        try {
            val seedDirectory = work.resolve("completed").apply { check(mkdir()) }
            val sources = work.resolve("sources").apply { check(mkdir()) }
            val incoming = work.resolve("incoming").apply { check(mkdir()) }
            val seedBytes = ByteArray(65_536) { (it * 31).toByte() }
            val completed = seedDirectory.resolve("held-seeder.bin").apply { writeBytes(seedBytes) }
            val wanted = sources.resolve("held-download.bin").apply {
                writeBytes(ByteArray(65_536) { (it * 17).toByte() })
            }
            fun register(source: File, target: File): String {
                val bytes = TorrentBuilder().path(source).pieceSize(16 * 1024)
                    .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
                val result = engine.addStopped(bytes, target) as LocalAddResult.AddedStopped
                return result.status.infoHash.also { hashes.add(it) }
            }
            val seed = register(completed, seedDirectory)
            val download = register(wanted, incoming)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(seed).outcome)
            await("completed fixture to seed") { engine.status(seed)?.state == LocalTransferState.SEEDING }
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(download).outcome)
            await("incomplete fixture to download") {
                engine.status(download)?.state == LocalTransferState.DOWNLOADING
            }

            // The real volume is below a supported configured floor. The fixture never fills its disk.
            val free = StatFs(incoming.absolutePath).availableBytes
            val floor = LocalSpaceGuardPolicy.FLOORS.last()
            assertTrue("The real emulator volume must be below a supported free-space floor",
                free in 128L * 1024 * 1024 until floor)
            assertTrue(store.setSettings(LocalSpaceGuardPolicy.Settings(enabled = true, floorBytes = floor)))
            LocalEngineService.start(context)
            await("the service to confirm the real low-space hold") {
                engine.status(download)?.stopped == true &&
                    LocalSpaceGuardStore(context).read().marks[download] == LocalSpaceGuardPolicy.Mark.HELD
            }
            val held = LocalSpaceGuardStore(context).read()
            assertEquals(mapOf(download to LocalSpaceGuardPolicy.Mark.HELD), held.marks)
            fun assertMeasuredFree(observed: Long?) {
                val recorded = requireNotNull(observed)
                val independent = StatFs(incoming.absolutePath).availableBytes
                assertTrue(recorded in 1 until floor && independent < floor)
                // Allow ordinary concurrent emulator writes between these two measurements.
                assertTrue(abs(recorded - independent) <= 64L * 1024 * 1024)
            }
            assertMeasuredFree(held.lastFreeBytes)
            await("a single download hold notice") {
                notifications.activeNotifications.any {
                    it.id == LocalSpaceGuardText.NOTIFICATION_ID &&
                        it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)
                            ?.startsWith("1 download was paused") == true
                }
            }
            assertEquals(LocalTransferState.SEEDING, engine.status(seed)?.state)
            assertEquals(0L, requireNotNull(engine.status(download)).payloadDownloadedBytes)

            // Hold remained the observed outcome while the service continued running.
            assertTrue(engine.status(download)?.stopped == true)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(download).outcome)
            await("the service to retain the explicit Resume override") {
                engine.status(download)?.stopped == false &&
                    LocalSpaceGuardStore(context).read().marks[download] == LocalSpaceGuardPolicy.Mark.OVERRIDE
            }
            val overridden = LocalSpaceGuardStore(context).read()
            assertEquals(mapOf(download to LocalSpaceGuardPolicy.Mark.OVERRIDE), overridden.marks)
            // Clear only the displayed measurement. Its return witnesses a subsequent service poll.
            assertTrue(store.writeMarks(overridden.marks, freeBytes = null))
            await("a later service poll to keep the explicit Resume active") {
                val state = LocalSpaceGuardStore(context).read()
                state.lastFreeBytes != null && state.marks == overridden.marks &&
                    engine.status(download)?.stopped == false
            }
            assertMeasuredFree(LocalSpaceGuardStore(context).read().lastFreeBytes)
            assertEquals(LocalTransferState.SEEDING, engine.status(seed)?.state)
            assertArrayEquals(seedBytes, completed.readBytes())
            assertEquals(0L, requireNotNull(engine.status(download)).payloadDownloadedBytes)
        } catch (failure: Throwable) {
            testFailure = failure
            throw failure
        } finally {
            try {
                context.stopService(Intent(context, LocalEngineService::class.java))
                val saved = store.setSettings(previous.settings)
                val removed = hashes.map { engine.removeKeepingData(it) }.all { it }
                val restored = store.writeMarks(previous.marks, previous.lastFreeBytes)
                notifications.cancel(LocalSpaceGuardText.NOTIFICATION_ID)
                val deleted = work.deleteRecursively()
                assertTrue("All test-owned state must be restored", saved && removed && restored && deleted)
                assertEquals(previous, LocalSpaceGuardStore(context).read())
                assertEquals(emptyList<String>(), engine.completeIdentityInventory())
            } catch (cleanupFailure: Throwable) {
                val original = testFailure ?: throw cleanupFailure
                original.addSuppressed(cleanupFailure)
            }
        }
    }

    /** The real service measures a saved folder limit and holds only the download that cannot fit. */
    @Test fun savedFolderLimitHoldsOnlyTheDownloadThatDoesNotFit() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("chunksSpaceHold") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val store = LocalSpaceGuardStore(context)
        val previous = store.read()
        assertFalse(previous.settings.enabled || previous.settings.enforceLimits)
        val engine = LocalEngineHolder.get(context)
        assertEquals(emptyList<String>(), engine.completeIdentityInventory())
        val root = requireNotNull(LocalDownloadPlaces.appDownloads(context))
        val caps = LocalCapPreferenceStore(context)
        assertEquals(null, caps.get(root))
        val sources = Files.createTempDirectory(context.cacheDir.toPath(), "local-limit-").toFile()
        val target = File(root, "limit-fixture")
        val hashes = ArrayList<String>()
        try {
            assertTrue(target.mkdir())
            // Existing real blocks count toward the limit.
            File(target, "existing.bin").writeBytes(ByteArray(512 * 1024) { it.toByte() })
            val measured = LocalAllocatedFolderProbe.measureRoots(listOf(root))
            assertTrue(measured.complete)
            val used = requireNotNull(measured.allocatedBytes)
            assertTrue(used >= 512 * 1024)
            fun download(name: String, bytes: Int): String {
                val source = File(sources, name).apply { writeBytes(ByteArray(bytes) { (it * 17 + bytes).toByte() }) }
                val torrent = TorrentBuilder().path(source).pieceSize(16 * 1024)
                    .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
                val hash = (engine.addStopped(torrent, target) as LocalAddResult.AddedStopped).status.infoHash
                hashes += hash
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
                await("$name to download") { engine.status(hash)?.state == LocalTransferState.DOWNLOADING }
                return hash
            }
            val small = download("limit-small.bin", 64 * 1024)
            val large = download("limit-large.bin", 1024 * 1024)
            assertTrue(caps.set(root, used + 256 * 1024))
            assertTrue(LocalStorageLimits.anySaved(context))
            assertTrue(store.setSettings(LocalSpaceGuardPolicy.Settings(enforceLimits = true)))
            LocalEngineService.start(context)
            await("the service to hold the download that does not fit") {
                engine.status(large)?.stopped == true &&
                    LocalSpaceGuardStore(context).read().marks[large] == LocalSpaceGuardPolicy.Mark.HELD
            }
            assertEquals(mapOf(large to LocalSpaceGuardPolicy.Mark.HELD), LocalSpaceGuardStore(context).read().marks)
            assertEquals(false, engine.status(small)?.stopped)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(large).outcome)
            await("the service to respect the explicit Resume") {
                engine.status(large)?.stopped == false &&
                    LocalSpaceGuardStore(context).read().marks[large] == LocalSpaceGuardPolicy.Mark.OVERRIDE
            }
        } finally {
            context.stopService(Intent(context, LocalEngineService::class.java))
            hashes.forEach { engine.removeKeepingData(it) }
            caps.set(root, null)
            store.setSettings(previous.settings)
            store.writeMarks(previous.marks, previous.lastFreeBytes)
            context.getSystemService(NotificationManager::class.java).cancel(LocalSpaceGuardText.NOTIFICATION_ID)
            target.deleteRecursively()
            sources.deleteRecursively()
        }
    }

    private fun await(outcome: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 30_000L
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Did not observe $outcome" }
            SystemClock.sleep(100)
        }
    }
}
