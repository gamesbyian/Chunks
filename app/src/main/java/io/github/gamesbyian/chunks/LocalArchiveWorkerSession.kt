package io.github.gamesbyian.chunks

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Wall-clock budgets shared by the isolated archive formats and their parent session. */
internal object LocalArchiveDecodeTime {
    const val BIND_MS = 20_000L
    private const val WORKER_SETUP_MS = 25_000L

    /** Mirrors the native worker's wall-clock allowance (slow-device floor of 2 MiB/s). */
    fun decodeSeconds(inputBytes: Long, outputBudget: Long): Long =
        if (inputBytes < 0 || outputBudget < 0) 0L
        else minOf(86_400L, 10L + (inputBytes + outputBudget) / (2L * 1024 * 1024))

    fun parentMs(inputBytes: Long, outputBytes: Long): Long =
        BIND_MS + workerMs(inputBytes, outputBytes)

    private fun workerMs(inputBytes: Long, outputBytes: Long): Long =
        WORKER_SETUP_MS + decodeSeconds(inputBytes, outputBytes) * 1000

    /** One independent process backstop, even if the parent disappears during decode. */
    class Backstop {
        private val timer = Executors.newSingleThreadScheduledExecutor()
        private val retire = Runnable { android.os.Process.killProcess(android.os.Process.myPid()) }
        private val setup = timer.schedule(retire, WORKER_SETUP_MS, TimeUnit.MILLISECONDS)

        fun extend(inputBytes: Long, outputBytes: Long, additionalMs: Long = 0L) {
            timer.schedule(retire, workerMs(inputBytes, outputBytes) + additionalMs, TimeUnit.MILLISECONDS)
            setup.cancel(false)
        }
    }
}

/** One bounded request from an app archive owner, followed by independent Binder death. */
internal class LocalArchiveWorkerSession(
    private val context: Context,
    private val service: Class<out Service>,
    private val descriptor: String,
    private val retireTransaction: Int,
    private val cancelled: () -> Boolean,
    private val timeoutMs: Long = 20_000L,
    private val onDispatch: (Long) -> Unit = {}
) {
    /** The typed reply belongs to the isolated worker only after its Binder has died. */
    fun <T : Any> transact(code: Int, writeRequest: (Parcel) -> Unit, readReply: (Parcel) -> T?): T? = attempt { endpoint ->
        val input = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            input.writeInterfaceToken(descriptor)
            writeRequest(input)
            if (!endpoint.transact(code, input, reply, 0)) return@attempt null
            reply.readException()
            val uid = reply.readInt()
            val pid = reply.readInt()
            if (uid <= 0 || uid == Process.myUid() || pid <= 0 || pid == Process.myPid()) return@attempt null
            readReply(reply).takeIf { reply.dataAvail() == 0 }
        } finally {
            reply.recycle()
            input.recycle()
        }
    }

    fun <T> attempt(use: (IBinder) -> T?): T? {
        if (Looper.myLooper() == Looper.getMainLooper() || cancelled() ||
            Thread.currentThread().isInterrupted) return null
        val ready = CompletableFuture<IBinder?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) { ready.complete(service) }
            override fun onNullBinding(name: ComponentName) { ready.complete(null) }
            override fun onBindingDied(name: ComponentName) { ready.complete(null) }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val app = context.applicationContext
        val bound = runCatching {
            app.bindService(Intent(app, service), connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!bound) return null

        var request: FutureTask<T?>? = null
        try {
            val bindingDeadline = SystemClock.elapsedRealtime() + LocalArchiveDecodeTime.BIND_MS
            val endpoint = await(bindingDeadline, ready) ?: return null
            // The (possibly size-derived) work allowance starts only once the worker is connected.
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            val death = CountDownLatch(1)
            endpoint.linkToDeath({ death.countDown() }, 0)
            val reply = try {
                onDispatch(deadline)
                val exchange = FutureTask<T?> { use(endpoint) }
                request = exchange
                Thread(exchange, "Chunks archive binder").apply { isDaemon = true }.start()
                await(deadline, exchange)
            } finally {
                retire(endpoint)
            }
            if (!death.await(5, TimeUnit.SECONDS) || cancelled()) return null
            return reply
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } catch (_: Exception) {
            return null
        } finally {
            request?.cancel(true)
            app.unbindService(connection)
        }
    }

    private fun <T> await(deadline: Long, outcome: Future<T>): T? {
        while (!cancelled()) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return null
            try {
                val value = outcome.get(minOf(remaining, 100), TimeUnit.MILLISECONDS)
                return value.takeIf { SystemClock.elapsedRealtime() <= deadline }
            } catch (_: TimeoutException) {
                // Check cancellation before waiting on the same outcome again.
            }
        }
        return null
    }

    private fun retire(endpoint: IBinder) {
        val message = Parcel.obtain()
        try {
            message.writeInterfaceToken(descriptor)
            if (endpoint.isBinderAlive)
                endpoint.transact(retireTransaction, message, null, IBinder.FLAG_ONEWAY)
        } catch (_: android.os.RemoteException) {
            // The death recipient remains the authority on retirement.
        } finally {
            message.recycle()
        }
    }
}
