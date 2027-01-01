package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.BackgroundFaults.Kind
import io.github.gamesbyian.chunks.BackgroundFaults.Step
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.ResumeHostOsShadow
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientWriteUncertainException
import io.github.gamesbyian.chunks.rpc.SignInProblem
import io.github.gamesbyian.chunks.rpc.TransportFailure
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ResumeHostOsShadow::class])
class BackgroundFaultsTest {
    @get:Rule val temp = TemporaryFolder()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun await(what: String, ready: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000L
        while (!ready()) { check(System.nanoTime() < end) { what }; Thread.sleep(20) }
    }

    @Test fun nothingAFailureSaysIsEverKept() {
        val secret = "https://me:hunter2@box.example/rpc /home/me/Private.mkv 0123456789abcdef0123456789abcdef01234567"
        for (failure in listOf(IOException(secret), SignInProblem(secret), ClientRefusedException(secret), SecurityException(secret),
            IllegalStateException(secret, FileNotFoundException(secret)), object : RuntimeException(secret) {}))
            BackgroundFaults.note(context, Step.CLIENT_FEEDS, failure)
        await("every kind is recorded") { BackgroundFaults.log(context).read().size == 6 }
        val kept = File(context.noBackupFilesDir, "background-faults-v1").readText() +
            BackgroundFaults.log(context).read().joinToString("\n", transform = BackgroundFaults::line)
        for (part in secret.split(' ', '/', ':', '@').filter { it.length > 2 }) assertFalse(part, kept.contains(part))
        assertFalse(kept.contains("Exception"))
        assertTrue(kept.lines().filter { it.isNotEmpty() && " UTC" !in it }.all { Regex("[a-z.-]+ [a-z-]+ \\d+ \\d+").matches(it) })
    }

    @Test fun kindsComeFromTheClassAndItsCauses() {
        assertEquals(Kind.SIGN_IN, Kind.of(SignInProblem("x")))
        assertEquals(Kind.UNCONFIRMED, Kind.of(ClientWriteUncertainException("x")))
        assertEquals(Kind.STORAGE, Kind.of(IllegalStateException("x", FileNotFoundException("y"))))
        assertEquals(Kind.TIMEOUT, Kind.of(IOException("x", java.net.SocketTimeoutException("y"))))
        assertEquals(Kind.NETWORK, Kind.of(TransportFailure("x", TransportFailure.Stage.UNKNOWN)))
        assertEquals(Kind.SECURE_CONNECTION, Kind.of(javax.net.ssl.SSLException("x")))
        assertEquals(Kind.READ_WRITE, Kind.of(IOException("x")))
        assertEquals(Kind.STATE, Kind.of(IllegalStateException("x")))
        assertEquals(Kind.OTHER, Kind.of(ClassCastException("x")))
    }

    @Test fun workThatWasToldToStopIsNotAFailure() {
        BackgroundFaults.note(context, Step.CLIENT_COPIES, CancellationException("stop"))
        BackgroundFaults.note(context, Step.CLIENT_COPIES, InterruptedException())
        BackgroundFaults.note(context, Step.CLIENT_ORDER, IOException())
        await("the later failure is recorded") { BackgroundFaults.log(context).read().isNotEmpty() }
        assertEquals(listOf(Step.CLIENT_ORDER), BackgroundFaults.log(context).read().map { it.step })
    }

    @Test fun repeatsAreCountedInOneBoundedRecordThatSurvivesARestartAndEndsAfterAWeek() {
        val file = File(temp.root, "faults")
        var now = 1_800_000_000_000L
        val log = BackgroundFaults.Log(file) { now }
        log.record(Step.LOCAL_ORDER, Kind.STATE)
        val first = file.readText()
        repeat(50) { now += 1_000; log.record(Step.LOCAL_ORDER, Kind.STATE) }
        assertEquals("a step that fails every second is not written every second", first, file.readText())
        now += 60_000
        log.record(Step.LOCAL_ORDER, Kind.STATE)
        for (step in Step.entries) for (kind in Kind.entries) log.record(step, kind)
        val restarted = BackgroundFaults.Log(file) { now }.read()
        assertEquals(Step.entries.size * Kind.entries.size, restarted.size)
        assertEquals(53, restarted.single { it.step == Step.LOCAL_ORDER && it.kind == Kind.STATE }.count)
        assertTrue("${file.length()}", file.length() < 64 * 1024)
        now += 7L * 24 * 60 * 60_000 + 1
        assertEquals(emptyList<Any>(), log.read())
        log.record(Step.LOCAL_SAVE, Kind.STORAGE)
        assertEquals(1, file.readLines().size)
        file.writeText("garbage\ndevice.save-state storage -4 9\nunknown.step storage 1 $now\ndevice.save-state state 2 $now\n")
        assertEquals(listOf(Kind.STATE), BackgroundFaults.Log(file) { now }.read().map { it.kind })
    }

    /** A real step of the device service fails on an unreadable setting, and the monthly limit after it still counts. */
    @Test fun aFailedServiceStepIsNotedAndTheLaterStepsStillRun() {
        DesktopLibtorrent.ensureLoaded()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder()))
        engine.start()
        val holder = LocalEngineHolder::class.java.getDeclaredField("engine").apply { isAccessible = true }
        val previous = holder.get(null)
        holder.set(null, engine)
        try {
            val service = Robolectric.buildService(LocalEngineService::class.java).get()
            val poll = LocalEngineService::class.java.getDeclaredMethod("refresh", Long::class.javaPrimitiveType).apply { isAccessible = true }
            poll.invoke(service, 0L)
            BackgroundFaults.note(context, Step.CLIENT_CHECK, IOException())
            await("the marker is recorded") { BackgroundFaults.log(context).read().isNotEmpty() }
            assertEquals("healthy steps record nothing", listOf(Step.CLIENT_CHECK), BackgroundFaults.log(context).read().map { it.step })
            context.getSharedPreferences("local_rolling_warning", 0).edit().putString("enabled", "private").commit()
            val limit = LocalDataBudgetStore(context)
            assertTrue(limit.updateSettings { it.copy(enabled = true) })
            assertEquals(null, limit.read().usage)
            poll.invoke(service, 0L)
            await("the failed step is recorded") { BackgroundFaults.log(context).read().any { it.step == Step.LOCAL_DATA_WARNING } }
            assertEquals(2, BackgroundFaults.log(context).read().size)
            assertTrue("the monthly limit still counts", limit.read().usage != null)
        } finally { holder.set(null, previous); engine.close() }
    }
}
