package io.github.gamesbyian.chunks

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import java.io.File
import java.nio.file.Files
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.libtorrent4j.TorrentBuilder

/**
 * Emulator evidence for the local engine foreground service: ongoing notification
 * while a transfer runs, Stop all pauses and removes it, idle self-stop.
 * Not evidence for Doze, OEM task killers or the Android 15 six-hour limit.
 */
@RunWith(AndroidJUnit4::class)
class LocalEngineServiceInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val notifications get() = context.getSystemService(NotificationManager::class.java)
    private lateinit var work: File
    private val registrations = mutableListOf<Pair<LocalTorrentEngine, String>>()
    private var startedService = false

    @Before fun setUp() {
        // POST_NOTIFICATIONS exists from API 33; earlier releases show it unprompted.
        if (android.os.Build.VERSION.SDK_INT >= 33)
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        work = Files.createTempDirectory(context.filesDir.toPath(), "service-test-").toFile()
    }

    @After fun tearDown() {
        val failures = mutableListOf<Throwable>()
        fun cleanup(action: () -> Unit) {
            runCatching(action).exceptionOrNull()?.let(failures::add)
        }
        if (startedService) cleanup {
            context.stopService(Intent(context, LocalEngineService::class.java))
            waitFor("owned service and notification removed") { !serviceRunning() && !ongoing() }
        }
        for ((engine, infoHash) in registrations) cleanup {
            assertTrue("Retire the exact service fixture registration", engine.removeKeepingData(infoHash))
        }
        cleanup { requireOwnedRegistrationsAbsent() }
        if (failures.isEmpty()) cleanup {
            waitFor("owned native removal drained before deleting fixture files") {
                registrations.all { (engine, infoHash) -> engine.retiredNativeHandleDrained(infoHash) }
            }
        }
        if (failures.isEmpty() && ::work.isInitialized) cleanup {
            assertTrue("Remove the service fixture directory", work.deleteRecursively())
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun requireOwnedRegistrationsAbsent() {
        for ((engine, infoHash) in registrations) {
            val inventory = engine.completeIdentityInventory()
            assertTrue("Service fixture is still registered or inventory is unavailable",
                inventory != null && infoHash !in inventory)
        }
    }

    private fun register(engine: LocalTorrentEngine, torrent: ByteArray) =
        (engine.addStopped(torrent, work) as LocalAddResult.AddedStopped).status.also {
            registrations += engine to it.infoHash
        }

    private fun startService() {
        startedService = true
        LocalEngineService.start(context)
    }

    @Suppress("DEPRECATION") // Android still exposes this app's own services.
    private fun serviceRunning(): Boolean {
        val component = ComponentName(context, LocalEngineService::class.java)
        val manager = context.getSystemService(ActivityManager::class.java)
        return manager.getRunningServices(Int.MAX_VALUE).any { it.service == component }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 30_000
        while (!condition()) {
            if (SystemClock.elapsedRealtime() > deadline) fail("Timed out waiting for $what")
            Thread.sleep(100)
        }
    }

    private fun ongoing() = notifications.activeNotifications.any { it.id == LocalEngineService.NOTIFICATION_ID }

    @Test fun owningTeardownRejectsAStillRegisteredServiceFixture() {
        val fixture = File(work, "held-registration.bin").apply { writeBytes(ByteArray(20_000)) }
        val torrent = TorrentBuilder().path(fixture).pieceSize(16 * 1024).generate().entry().bencode()
        val engine = LocalEngineHolder.get(context)
        val registered = register(engine, torrent)
        assertTrue("The held fixture exists in the complete readback",
            engine.completeIdentityInventory()?.contains(registered.infoHash) == true)
        assertFalse("A live registration cannot be reported as drained",
            engine.retiredNativeHandleDrained(registered.infoHash))
        val failure = assertThrows(AssertionError::class.java) { requireOwnedRegistrationsAbsent() }
        assertEquals("Service fixture is still registered or inventory is unavailable", failure.message)
        // Leave the actual registration to the same checked @After used by the other cases.
    }

    @Test fun ongoingNotificationWhileRunningAndStopAllPausesEverything() {
        val root = File(work, "Service fixture").apply { mkdirs() }
        File(root, "data.bin").writeBytes(ByteArray(50_000).also { Random(3).nextBytes(it) })
        val originalSeed = File(root, "data.bin").readBytes()
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).generate().entry().bencode()
        val engine = LocalEngineHolder.get(context)
        val added = register(engine, torrent)
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(added.infoHash).outcome)

        startService()
        waitFor("ongoing notification") { ongoing() }

        context.startForegroundService(Intent(context, LocalEngineService::class.java)
            .setAction(LocalEngineService.ACTION_STOP_ALL))
        waitFor("transfer paused by Stop all") { engine.status(added.infoHash)?.stopped == true }
        waitFor("notification removed") { !ongoing() }
        assertArrayEquals("Stop all may not delete or mutate seed bytes",
            originalSeed, File(root, "data.bin").readBytes())
    }

    @Test fun notificationStopAllPausesEveryRunningTransferNotJustTheFirst() {
        fun torrent(name: String, seed: Int): ByteArray {
            val root = File(work, name).apply { mkdirs() }
            File(root, "payload.bin").writeBytes(ByteArray(65_536).also {
                Random(seed.toLong()).nextBytes(it)
            })
            return TorrentBuilder().path(root).pieceSize(16 * 1024).generate()
                .entry().bencode()
        }
        val firstTorrent = torrent("Batch one", 9)
        val secondTorrent = torrent("Batch two", 10)
        val firstBytes = File(work, "Batch one/payload.bin").readBytes()
        val secondBytes = File(work, "Batch two/payload.bin").readBytes()
        val engine = LocalEngineHolder.get(context)
        val first = register(engine, firstTorrent)
        val second = register(engine, secondTorrent)
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(first.infoHash).outcome)
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(second.infoHash).outcome)

        startService()
        waitFor("notification with both active transfers") { ongoing() }
        context.startForegroundService(Intent(context, LocalEngineService::class.java)
            .setAction(LocalEngineService.ACTION_STOP_ALL))
        waitFor("both transfers paused by one Stop all") {
            engine.status(first.infoHash)?.stopped == true &&
                engine.status(second.infoHash)?.stopped == true
        }
        waitFor("foreground notification removed after both paused") { !ongoing() }
        assertEquals(0L, engine.status(first.infoHash)?.payloadDownloadedBytes)
        assertEquals(0L, engine.status(second.infoHash)?.payloadDownloadedBytes)
        assertArrayEquals("First source bytes must survive Stop all unchanged",
            firstBytes, File(work, "Batch one/payload.bin").readBytes())
        assertArrayEquals("Second source bytes must survive Stop all unchanged",
            secondBytes, File(work, "Batch two/payload.bin").readBytes())
    }

    @Test fun serviceStopsItselfOnceNothingIsRunning() {
        val root = File(work, "Idle fixture").apply { mkdirs() }
        File(root, "idle.bin").writeBytes(ByteArray(40_000).also { Random(4).nextBytes(it) })
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).generate().entry().bencode()
        val engine = LocalEngineHolder.get(context)
        val added = register(engine, torrent)
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(added.infoHash).outcome)
        startService()
        waitFor("ongoing notification") { ongoing() }

        // Paused from the app, not via the notification: the service must notice and leave.
        assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(added.infoHash).outcome)
        waitFor("idle self-stop") { !ongoing() && !serviceRunning() }
    }
}
