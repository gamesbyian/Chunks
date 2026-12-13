package io.github.gamesbyian.chunks

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import java.io.File
import java.security.MessageDigest
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

/**
 * Opt-in two-process repro of sudden process death (#569), run only by
 * tools/process_death_repro.sh. Phase A seeds a transfer under the
 * foreground service and then SIGKILLs its own process with no warning,
 * no Stop all and no explicit resume save. Phase B, in a new process,
 * checks: no leftover ongoing notification, the transfer is restored
 * STOPPED (never auto-restarted), payload bytes are unchanged, and the
 * restored job rechecks to 100% when the user starts it.
 * Emulator evidence only; not OEM killers, Doze or a physical handset.
 */
@RunWith(AndroidJUnit4::class)
class LocalEngineProcessDeathInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val phase get() = InstrumentationRegistry.getArguments().getString("chunksDeathPhase")
    private val work get() = File(context.filesDir, "process-death-test")
    private val marker get() = File(context.filesDir, "process-death-test.marker")
    private val notifications get() = context.getSystemService(NotificationManager::class.java)

    private fun sha(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun waitFor(what: String, seconds: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + seconds * 1000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out after ${seconds}s waiting for $what")
            Thread.sleep(250)
        }
    }

    @Test fun phaseA_seedUnderServiceThenDieWithoutWarning() {
        assumeTrue("Run through tools/process_death_repro.sh only", phase == "a")
        if (android.os.Build.VERSION.SDK_INT >= 33)
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        assertFalse("Preserve a previously armed process-death receipt", marker.exists())
        assertTrue("Acquire a new process-death fixture directory", work.mkdir())
        val root = File(work, "Death fixture").apply { assertTrue(mkdir()) }
        val payload = File(root, "payload.bin").apply {
            writeBytes(ByteArray(128_000).also { Random(5690).nextBytes(it) })
        }
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).generate().entry().bencode()
        val engine = LocalEngineHolder.get(context)
        val added = (engine.addStopped(torrent, work) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(added.infoHash).outcome)
        LocalEngineService.start(context)
        // The initial foreground notification is published inside onStartCommand.
        // Kill only after a completed service poll, when Android has received
        // the START_NOT_STICKY result for that start command.
        waitFor("ongoing notification after a completed service poll", 30) {
            notifications.activeNotifications.any {
                it.id == LocalEngineService.NOTIFICATION_ID &&
                    it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ==
                    "1 transfer running · 100% average"
            }
        }
        waitFor("running at 100%", 60) {
            engine.status(added.infoHash)?.let { !it.stopped && it.progressPpm == 1_000_000 } == true
        }
        assertTrue("Create only this phase A receipt", marker.createNewFile())
        marker.writeText(added.infoHash + "\n" + sha(payload) + "\n" + payload.absolutePath)
        android.util.Log.i("ChunksDeath", "CHUNKS_DEATH armed pid=${android.os.Process.myPid()} hash=${added.infoHash}")
        // Sudden death: no Stop all, no onDestroy, no explicit resume save.
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    @Test fun phaseB_restoredStoppedWithBytesIntactAndRechecks() {
        assumeTrue("Run through tools/process_death_repro.sh only", phase == "b")
        assertTrue("phase A did not arm", marker.isFile)
        assertTrue("Phase A receipt must be an owned file",
            File(context.filesDir.canonicalFile, marker.name) == marker.canonicalFile)
        val receipt = marker.readLines()
        assertEquals("Expected one phase A identity, digest and path", 3, receipt.size)
        val (hash, digest, path) = receipt
        assertTrue(hash.matches(Regex("[a-f0-9]{40}")))
        assertTrue(digest.matches(Regex("[a-f0-9]{64}")))
        val root = File(work, "Death fixture")
        val payload = File(root, "payload.bin")
        assertTrue("Cold receipt must name the phase A fixture", payload.absolutePath == path)
        val exactWork = File(context.filesDir.canonicalFile, work.name)
        assertTrue("Owned fixture cannot redirect cleanup", exactWork == work.canonicalFile)
        assertTrue("Owned payload cannot resolve outside the fixture",
            File(exactWork, "Death fixture/payload.bin") == payload.canonicalFile)
        var originalFailure: Throwable? = null
        try {
            assertFalse("killed process left an ongoing notification",
                notifications.activeNotifications.any { it.id == LocalEngineService.NOTIFICATION_ID })
            assertEquals("payload bytes changed", digest, sha(payload))
            val engine = requireNotNull(LocalEngineHolder.restoreIfSaved(context)) { "saved transfer was not restored" }
            assertTrue("Cold restore reported a storage problem", engine.restoreProblems.isEmpty())
            val restored = requireNotNull(engine.status(hash)) { "transfer missing after restart" }
            assertTrue("Cold registration must own the fixture backing", exactWork == File(restored.savePath).canonicalFile)
            assertTrue("restored transfer must not auto-start", restored.stopped)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
            waitFor("recheck to 100%", 90) { engine.status(hash)?.progressPpm == 1_000_000 }
            assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(hash).outcome)
            assertEquals("payload bytes changed after recheck", digest, sha(payload))
            assertTrue("Retire only the cold fixture registration", engine.removeKeepingDataIfMatching(
                hash, restored.name, restored.savePath, restored.nativeReviewToken))
            waitFor("native retirement before process-death fixture cleanup", 15) {
                engine.completeIdentityInventory()?.let { hash !in it } == true &&
                    engine.retiredNativeHandleDrained(hash)
            }
            assertEquals("Retirement must leave the owned payload intact", digest, sha(payload))
        } catch (failure: Throwable) {
            originalFailure = failure
            throw failure
        } finally {
            val failure = runCatching { retireService() }.exceptionOrNull()
            if (failure != null) {
                originalFailure?.addSuppressed(failure) ?: throw failure
            }
        }
        // Keep the cold receipt and backing if recovery or retirement is unconfirmed.
        assertTrue("Delete only the retired fixture backing", work.deleteRecursively() && !work.exists())
        assertTrue("Retire the exact phase A receipt", marker.delete() && !marker.exists())
        android.util.Log.i("ChunksDeath",
            "CHUNKS_DEATH restored_stopped=true recheck_ppm=1000000 sha_unchanged=true " +
                "native_retired=true service_retired=true backing_retired=true")
    }

    @Suppress("DEPRECATION") // The disposable guest exposes only this app's services.
    private fun retireService() {
        context.stopService(Intent(context, LocalEngineService::class.java))
        val component = ComponentName(context, LocalEngineService::class.java)
        val manager = context.getSystemService(ActivityManager::class.java)
        waitFor("process-death fixture service and notification retirement", 15) {
            manager.getRunningServices(Int.MAX_VALUE).none { it.service == component } &&
                notifications.activeNotifications.none { it.id == LocalEngineService.NOTIFICATION_ID }
        }
    }
}
