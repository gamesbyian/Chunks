package io.github.gamesbyian.chunks

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.external.IsolatedArchiveDecoderTestService
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

private const val FIXTURE_DIGEST = "05abc6df769ec4637bcb82ddc1b5514d910d62502b40c1336aa15436405e2696"

private fun originalArchivePlaintext(): ByteArray {
    val block = (0 until 32).flatMap {
        MessageDigest.getInstance("SHA-256").digest(it.toString().toByteArray(Charsets.US_ASCII)).asIterable()
    }.toByteArray()
    return block + block.copyOf(24)
}

/** Joins the app's real verified input and independently read-back output with the test-only decoder. */
internal fun verifyIsolatedArchiveDecode(
    context: Context, privateCache: File, volumes: List<LocalArchiveDiskStage.ReadOnlyVolume>
) {
    val expected = originalArchivePlaintext()
    var decoderResult: Result<String>? = null
    val verified = LocalArchiveOutputStage.withVerifiedOutput(privateCache, expected.size.toLong(), { false },
        decodeAndRetire = { output, budget ->
            runCatching { decodeInIsolatedTestProcess(context, volumes, output, budget.toInt()) }
                .also { decoderResult = it }.getOrNull()
        }) { manifest, bytes ->
        assertEquals(listOf(LocalArchiveOutputManifest.Member("known.bin", 1048, FIXTURE_DIGEST)), manifest.members)
        assertArrayEquals(expected, bytes.readBytes())
        true
    }
    decoderResult?.getOrThrow()
    assertEquals("App output boundary did not verify isolated decoder bytes", true, verified)
}

internal fun verifyOwnedArchivePublication(
    context: Context, privateCache: File, engine: LocalTorrentEngine,
    review: LocalArchiveInventory.Review, candidate: RarVolumeCandidates.Candidate,
    automatic: Boolean = false, wholeTorrent: Boolean = false
) {
    var calls = 0
    var decoderFailure: Throwable? = null
    val appWorker = if (InstrumentationRegistry.getArguments().getString("chunksArchiveAppWorker") == "true")
        LocalRarAndroidWorker(context) { false } else null
    val worker = LocalRarDownloadsExtraction.Worker { legacy, input, output, budget ->
        check(!legacy)
        calls++
        runCatching {
            if (appWorker != null) appWorker.decodeAndRetire(legacy, input, output, budget)
            else decodeInIsolatedTestProcess(context, input, output, budget.toInt())
        }
            .onFailure { decoderFailure = it }.getOrNull()
    }
    fun extract(approved: Boolean) = if (automatic)
        LocalRarDownloadsExtraction.extractAutomatically(context, engine, review, candidate, privateCache, worker) {
            approved
        }
    else LocalRarDownloadsExtraction.extract(context, engine, review, candidate, privateCache, worker) { approved }

    val settings = LocalArchiveAutomaticSettings(context)
    val initial = settings.read()
    try {
        if (automatic) {
            assertEquals(LocalArchiveAutomaticSettings.Values(), initial)
            val blocked = listOf(LocalArchiveAutomaticSettings.Values(false, false),
                LocalArchiveAutomaticSettings.Values(false, true)) +
                if (wholeTorrent) emptyList() else listOf(LocalArchiveAutomaticSettings.Values(true, false))
            for (values in blocked) {
                assertTrue(settings.save(values))
                assertEquals(values, LocalArchiveAutomaticSettings(context).read())
                assertEquals(LocalRarDownloadsExtraction.Outcome.Refused, extract(true))
            }
            assertTrue(settings.save(LocalArchiveAutomaticSettings.Values(true, early = !wholeTorrent)))
        }
        assertEquals(LocalRarDownloadsExtraction.Outcome.Refused, extract(false))
        assertEquals(0, calls)
        val outcome = extract(true)
        decoderFailure?.let { throw it }
        val published = requireNotNull(outcome as? LocalRarDownloadsExtraction.Outcome.Published) {
            "Owned archive transaction did not publish"
        }.receipt
        var primary: Throwable? = null
        try {
            assertEquals(1, calls)
            assertEquals(FIXTURE_DIGEST, published.sha256)
            assertArrayEquals(originalArchivePlaintext(),
                requireNotNull(context.contentResolver.openInputStream(published.uri)).use { it.readBytes() })
            assertEquals(LocalRarDownloadsExtraction.Outcome.PreviouslyPublished(published.operationId), extract(true))
            assertEquals("A duplicate must not call the decoder", 1, calls)
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            try {
                assertEquals(1, context.contentResolver.delete(published.uri, null, null))
            } catch (cleanup: Throwable) {
                primary?.addSuppressed(cleanup) ?: throw cleanup
            }
        }
    } finally {
        if (automatic) assertTrue(settings.save(initial))
    }
}

private fun decodeInIsolatedTestProcess(
    context: Context, volumes: List<LocalArchiveDiskStage.ReadOnlyVolume>,
    output: ParcelFileDescriptor, budget: Int
): String {
    require(volumes.size == 2)
    val ready = ArrayBlockingQueue<IBinder>(1)
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) { ready.offer(service) }
        override fun onServiceDisconnected(name: ComponentName) = Unit
    }
    val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
    val request = Intent().setClassName(testPackage, IsolatedArchiveDecoderTestService::class.java.name)
    check(context.bindService(request, connection, Context.BIND_AUTO_CREATE)) { "Decoder bind refused" }
    val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "archive-decode-witness").apply {
        isDaemon = true
    } }
    try {
        val worker = checkNotNull(ready.poll(12, TimeUnit.SECONDS)) { "No isolated decoder Binder" }
        val dead = CountDownLatch(1)
        val recipient = IBinder.DeathRecipient { dead.countDown() }
        worker.linkToDeath(recipient, 0)
        var firstFailure: Throwable? = null
        try {
            return executor.submit<String> {
                val input = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    input.writeInterfaceToken(IsolatedArchiveDecoderTestService.INTERFACE)
                    input.writeInt(budget)
                    volumes.forEach { it.descriptor.writeToParcel(input, 0) }
                    output.writeToParcel(input, 0)
                    check(worker.transact(IsolatedArchiveDecoderTestService.DECODE, input, reply, 0))
                    reply.readException()
                    val uid = reply.readInt()
                    val pid = reply.readInt()
                    check(uid > 0 && uid != Process.myUid() && pid > 0 && pid != Process.myPid())
                    checkNotNull(reply.readString()) { "Native decoder refused the verified fixture" }
                        .also { check(reply.dataAvail() == 0) }
                } finally {
                    reply.recycle()
                    input.recycle()
                }
            }.get(15, TimeUnit.SECONDS)
        } catch (failure: Throwable) {
            firstFailure = failure
            throw failure
        } finally {
            try {
                if (worker.isBinderAlive) {
                    val retirement = Parcel.obtain()
                    try {
                        retirement.writeInterfaceToken(IsolatedArchiveDecoderTestService.INTERFACE)
                        check(worker.transact(IsolatedArchiveDecoderTestService.RETIRE, retirement, null, IBinder.FLAG_ONEWAY))
                    } catch (failure: android.os.DeadObjectException) {
                        if (worker.isBinderAlive) throw failure
                    } finally { retirement.recycle() }
                }
                check(dead.await(10, TimeUnit.SECONDS)) { "No isolated decoder Binder death after retirement" }
            } catch (retirementFailure: Throwable) {
                firstFailure?.addSuppressed(retirementFailure) ?: throw retirementFailure
            }
        }
    } finally {
        executor.shutdownNow()
        context.unbindService(connection)
    }
}
