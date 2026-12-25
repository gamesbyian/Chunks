package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.LocalDownloadsCopyRuns.Outcome
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LocalDownloadsCopyRunsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private fun result(text: String) = Outcome(single = LocalSingleLibraryMediaStoreCopy.Result(LocalSingleLibraryMediaStoreCopy.State.BLOCKED, text))
    private val stopped = result("stopped")
    private val failed = result("failed")
    private var services = 0
    private fun begin(key: String, work: ((String) -> Unit, () -> Boolean) -> Outcome) =
        LocalDownloadsCopyRuns.begin(context, key, "Checking", stopped, failed, { services++ }, work)
    private fun settled(key: String): Outcome {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (LocalDownloadsCopyRuns.running[key] != null && System.nanoTime() < end) Thread.sleep(5)
        return requireNotNull(LocalDownloadsCopyRuns.outcomes[key])
    }

    @After fun clear() { listOf("a", "b", "c").forEach { LocalDownloadsCopyRuns.stop(it); settledOrNone(it); LocalDownloadsCopyRuns.forget(it) } }
    private fun settledOrNone(key: String) { if (LocalDownloadsCopyRuns.running[key] != null) settled(key) }

    @Test fun copiesRunOneAtATimeAndKeepTheirOwnResults() {
        val go = CountDownLatch(1)
        assertTrue(begin("a") { progress, _ -> progress("Saving 1 of 2"); go.await(10, TimeUnit.SECONDS); result("a") })
        assertTrue(begin("b") { _, _ -> result("b") })
        assertFalse("the same transfer is copied once at a time", begin("a") { _, _ -> result("again") })
        assertEquals("Waiting for another copy", LocalDownloadsCopyRuns.running["b"]?.doing)
        assertEquals(2, LocalDownloadsCopyRuns.active)
        // The service stays for both, although no transfer runs.
        assertEquals(LocalServicePoll.Delivering, LocalServicePoll.classify(emptyList(), 0, LocalFolderDeliveryRunner.pending(context, emptyList())))
        go.countDown()
        assertEquals("a", settled("a").single?.message)
        assertEquals("b", settled("b").single?.message)
        assertEquals(0, LocalDownloadsCopyRuns.active)
        assertEquals(LocalServicePoll.Idle, LocalServicePoll.classify(emptyList(), 0, LocalFolderDeliveryRunner.pending(context, emptyList())))
        assertEquals(2, services)
        LocalDownloadsCopyRuns.forget("a")
        assertNull(LocalDownloadsCopyRuns.outcomes["a"])
    }

    @Test fun stoppingEndsAWaitingCopyAtOnceAndLetsTheRunningOneRecordItsResult() {
        val begun = CountDownLatch(1)
        begin("a") { _, cancelled -> begun.countDown(); while (!cancelled()) Thread.sleep(5); result("partial") }
        assertTrue(begun.await(10, TimeUnit.SECONDS))
        var ran = false
        begin("b") { _, _ -> ran = true; result("b") }
        LocalDownloadsCopyRuns.stop("b")
        assertEquals("stopped", LocalDownloadsCopyRuns.outcomes["b"]?.single?.message)
        LocalDownloadsCopyRuns.forget("a")
        LocalDownloadsCopyRuns.stopAll()
        assertEquals("partial", settled("a").single?.message)
        begin("c") { _, _ -> result("c") }
        assertEquals("c", settled("c").single?.message)
        assertFalse(ran)
    }

    @Test fun aFaultIsReportedAndTheNextCopyRuns() {
        begin("a") { _, _ -> error("fault") }
        assertEquals("failed", settled("a").single?.message)
        begin("a") { _, _ -> result("a") }
        assertEquals("a", settled("a").single?.message)
    }
}
