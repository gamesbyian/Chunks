package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies the user controls and the foreground service against real native rate limits. */
@RunWith(AndroidJUnit4::class)
class InstalledLocalSpeedCalendarTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun nativeLimitsFollowTheReviewedWindowAndReturnToNormalAtItsBoundary() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("chunksLocalObservations") == "authorized")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val store = LocalSpeedCalendarStore(context)
        val previous = requireNotNull(store.read())
        val previousRates = LocalEngineHolder.rateLimitsPreferred(context)
        assertEquals(LocalSpeedCalendarState(), previous)
        assertTrue(!LocalEngineHolder.dhtPreferred(context))
        val folder = Files.createTempDirectory(context.cacheDir.toPath(), "speed-calendar-witness").toFile()
        val payload = ByteArray(65_536) { (it % 227).toByte() }
        val file = folder.resolve("speed-calendar-witness.bin").apply { writeBytes(payload) }
        val built = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
            file.name, listOf(TorrentMetainfoBuilder.Entry(listOf(file.name), payload.size.toLong()) {
                payload.inputStream()
            }), trackerTiers = emptyList(), private = true, pieceLength = 16 * 1024))
        val hash = built.infoHashV1
        val normal = LocalRateLimits(84 * 1024, 33 * 1024)
        val alternate = LocalRateLimits(25 * 1024, 13 * 1024)
        val launch = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        var ownsTransfer = false
        try {
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                val engine = LocalEngineHolder.get(context)
                assertEquals(emptyList<String>(), engine.completeIdentityInventory())
                assertTrue(LocalEngineHolder.setRateLimitsPreferred(context, normal))
                assertEquals(normal, engine.rateLimits())
                val added = engine.addStopped(built.torrent, folder) as LocalAddResult.AddedStopped
                ownsTransfer = true
                val generation = added.status.nativeReviewToken
                assertTrue(generation.isNotEmpty())
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
                rule.waitUntil(30_000) { engine.status(hash)?.state == LocalTransferState.SEEDING }
                lateinit var activity: MainActivity
                scenario.onActivity {
                    activity = it
                    LocalEngineService.start(it)
                }

                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
                LazyComposeActions.activateOnce(rule, hasText("Seeding & limits") and hasClickAction())
                val minute = Instant.now().atZone(ZoneOffset.UTC).truncatedTo(ChronoUnit.MINUTES)
                val start = minute.minusMinutes(1)
                val end = minute.plusMinutes(3)
                val schedule = LocalSpeedCalendar(true, "Café 雪", ZoneOffset.UTC,
                    setOf(start.dayOfWeek), start.toLocalTime(), end.toLocalTime(), alternate)
                assertTrue(LocalEngineHolder.saveSpeedCalendar(context, previous, LocalSpeedCalendarState(schedule)))
                assertEquals(alternate, engine.rateLimits())

                LazyComposeActions.activateOnce(rule, hasText("Speed calendar…") and hasClickAction())
                LazyComposeActions.activateOnce(rule, hasText("Review saved speed calendar") and hasClickAction())
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                LazyComposeActions.activateOnce(rule, hasText("Copy calendar") and hasClickAction())
                val expected = listOf(
                    "Café 雪",
                    "Local speed calendar enabled",
                    "Time zone Z",
                    "Starts on " + start.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault()),
                    "Window ${start.toLocalTime()} to ${end.toLocalTime()}",
                    "Download limit 25600 B/s",
                    "Upload limit 13312 B/s"
                ).joinToString("\n")
                rule.observeClipboardTimeout(activity, ClipboardFocusCase.SPEED_CALENDAR) {
                    rule.waitUntil(5_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected }
                }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                assertEquals(alternate, engine.rateLimits())
                LazyComposeActions.activateOnce(rule, hasText("Done") and hasClickAction())
                LazyComposeActions.activateOnce(rule, hasText("Use normal limits until this window ends") and hasClickAction())
                try {
                    rule.waitUntil(15_000) { store.read()?.overrideWindow?.end == end.toInstant() }
                } catch (failure: ComposeTimeoutException) {
                    val saved = store.read()
                    Log.i("ChunksCalendarWitness", "CHUNKS_SAFE_DIAG speed-calendar " +
                        "sameCalendar=${saved?.calendar == schedule} " +
                        "hasOverride=${saved?.overrideWindow != null} " +
                        "activeWindow=${schedule.windowAt(Instant.now()) != null} " +
                        "nativeNormal=${engine.rateLimits() == normal}")
                    throw failure
                }
                assertEquals(normal, engine.rateLimits())
                assertEquals(normal, LocalEngineHolder.rateLimitsPreferred(context))
                assertTrue("Manual resume needs an active window", Instant.now() < end.toInstant())
                LazyComposeActions.activateOnce(rule, hasText("Resume scheduled limits") and hasClickAction())
                rule.waitUntil(15_000) { engine.rateLimits() == alternate && store.read()?.overrideWindow == null }

                assertTrue("The alternate limits must be observed before the actual end",
                    Instant.now() < end.toInstant())
                rule.waitUntil(210_000) { Instant.now() >= end.toInstant() && engine.rateLimits() == normal }
                assertEquals(LocalSpeedCalendarState(schedule), store.read())
                val after = requireNotNull(engine.status(hash))
                assertEquals(LocalTransferState.SEEDING, after.state)
                assertEquals(generation, after.nativeReviewToken)
                assertArrayEquals(payload, file.readBytes())
            }
        } finally {
            context.stopService(Intent(context, LocalEngineService::class.java))
            val engine = LocalEngineHolder.current()
            if (ownsTransfer && engine != null) {
                assertTrue(engine.removeKeepingData(hash))
                assertNull(engine.status(hash))
            }
            val current = store.read()
            if (current != previous) assertTrue(LocalEngineHolder.saveSpeedCalendar(context, current, previous))
            assertTrue(LocalEngineHolder.setRateLimitsPreferred(context, previousRates))
            assertTrue(folder.deleteRecursively())
        }
    }
}
