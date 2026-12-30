package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalInventoryDetailDemand
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalScreenInventoryProducerTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun mountedConsumersShareOneListAndItsExactMutationRevision() = runBlocking {
        val worker = Executors.newSingleThreadExecutor()
        val pump = LocalScreenObservationPump<LocalScreenInventoryProducer.Read>(worker)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val fence = LocalScreenObservationRevision()
        val demand = LocalInventoryDetailDemand(trackerRegistrations = setOf("locator" to "registration"))
        val producer = LocalScreenInventoryProducer(scope, pump, fence) { _, mayRestore, requested ->
            assertTrue(mayRestore())
            assertEquals(demand, requested)
            calls.incrementAndGet()
            entered.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS))
            LocalScreenInventory(true, emptyList())
        }
        val device = CompletableDeferred<LocalInventoryUpdate>()
        val combined = CompletableDeferred<LocalInventoryUpdate>()
        val deviceJob = launch(start = CoroutineStart.UNDISPATCHED) {
            producer.observe(context, { true }, details = { demand }) { device.complete(it) }
        }
        val combinedJob = launch(start = CoroutineStart.UNDISPATCHED) { producer.observe(context, { false }) { combined.complete(it) } }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertTrue(fence.beginMutation())
            fence.settledMutation()
            release.countDown()
            val beforeCommand = withTimeout(3_000) { device.await() } as LocalInventoryUpdate.Observed
            assertSame(beforeCommand, withTimeout(3_000) { combined.await() })
            assertEquals(1, calls.get())
            assertFalse(fence.acceptObservation(beforeCommand.revision, beforeCommand.inventory.transfers))
            assertTrue(fence.blocksMutations())
        } finally {
            release.countDown()
            deviceJob.cancelAndJoin()
            combinedJob.cancelAndJoin()
            scope.cancel()
            worker.shutdownNow()
        }
    }

    @Test fun canceledDeviceCannotAuthorizeCombinedRestore() = runBlocking {
        val worker = Executors.newSingleThreadExecutor()
        val pump = LocalScreenObservationPump<LocalScreenInventoryProducer.Read>(worker)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val checked = CompletableDeferred<Boolean>()
        val producer = LocalScreenInventoryProducer(scope, pump, LocalScreenObservationRevision()) { _, mayRestore, _ ->
            entered.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS))
            val allowed = mayRestore()
            checked.complete(allowed)
            LocalScreenInventory(false, emptyList(), checkedForSavedTransfers = allowed)
        }
        val device = launch(start = CoroutineStart.UNDISPATCHED) { producer.observe(context, { true }) {} }
        val combined = launch(start = CoroutineStart.UNDISPATCHED) { producer.observe(context, { false }) {} }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            device.cancelAndJoin()
            release.countDown()
            assertFalse(withTimeout(3_000) { checked.await() })
        } finally {
            release.countDown()
            device.cancelAndJoin()
            combined.cancelAndJoin()
            scope.cancel()
            worker.shutdownNow()
        }
    }
}
