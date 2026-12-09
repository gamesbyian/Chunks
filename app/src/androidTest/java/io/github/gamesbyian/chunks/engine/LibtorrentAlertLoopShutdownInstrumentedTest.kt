package io.github.gamesbyian.chunks.engine

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.util.Collections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

/**
 * Dependency assurance #2662 (aldenml/libtorrent4j#303) on the installed Android runtime: the alert-loop
 * shutdown guard attaches to the real native session's alert thread, and repeated stop while
 * torrents are producing alerts lets no uncaught exception reach the process default handler,
 * which on Android would kill the app.
 */
@RunWith(AndroidJUnit4::class)
class LibtorrentAlertLoopShutdownInstrumentedTest {
    @Test fun repeatedStopWithActiveAlertsLeaksNoUncaughtExceptionAndTheGuardIsInstalled() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath()
        val root = Files.createTempDirectory(cache, "chunks-alert-loop-").toFile()
        val escaped = Collections.synchronizedList(mutableListOf<Throwable>())
        val previousDefault = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            escaped += error
            if (!thread.name.startsWith("SessionManager")) previousDefault?.uncaughtException(thread, error)
        }
        try {
            val payload = File(root, "alerts.bin").apply { writeBytes(ByteArray(256 * 1024) { (it % 249).toByte() }) }
            val metainfo = TorrentBuilder().path(payload).pieceSize(16 * 1024)
                .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
            repeat(20) { cycle ->
                LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
                    engine.start()
                    assertEquals(LibtorrentAlertLoopShutdownGuard.Installation.INSTALLED,
                        engine.alertLoopGuardInstallation)
                    val added = engine.addStopped(metainfo, root)
                    assertTrue("$cycle $added", added is LocalAddResult.AddedStopped)
                    val key = (added as LocalAddResult.AddedStopped).status.infoHash
                    // Checking and state alerts are in flight when close() stops the session.
                    engine.resume(key)
                    Thread.sleep((cycle % 5) * 20L)
                }
            }
            Thread.sleep(500)
            assertTrue("$escaped", escaped.isEmpty())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousDefault)
            root.deleteRecursively()
        }
    }
}
