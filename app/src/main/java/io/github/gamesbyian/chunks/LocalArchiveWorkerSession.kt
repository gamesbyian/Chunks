package io.github.gamesbyian.chunks

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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
    fun <T> attempt(use: (IBinder) -> T?): T? {
        if (Looper.myLooper() == Looper.getMainLooper() || cancelled() ||
            Thread.currentThread().isInterrupted) return null
        val ready = ArrayBlockingQueue<IBinder>(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) { ready.offer(service) }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val app = context.applicationContext
        val bound = runCatching {
            app.bindService(Intent(app, service), connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!bound) return null

        val thread = Executors.newSingleThreadExecutor { action ->
            Thread(action, "Chunks archive binder").apply { isDaemon = true }
        }
        try {
            val bound = SystemClock.elapsedRealtime() + BIND_TIMEOUT_MS
            val endpoint = await(bound) { ready.poll(it, TimeUnit.MILLISECONDS) } ?: return null
            // The (possibly size-derived) work allowance starts only once the worker is connected.
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            val death = CountDownLatch(1)
            endpoint.linkToDeath({ death.countDown() }, 0)
            val reply = try {
                onDispatch(deadline)
                val request = thread.submit<T?> { use(endpoint) }
                // A finished exchange ends the wait even when its answer is a refusal (null);
                // only an unfinished one runs on to the allowance.
                awaitDone(deadline) { wait ->
                    try { request.get(wait, TimeUnit.MILLISECONDS); true } catch (_: TimeoutException) { false }
                }
                if (request.isDone) request.get() else null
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
            thread.shutdownNow()
            app.unbindService(connection)
        }
    }

    private companion object {
        const val BIND_TIMEOUT_MS = 20_000L
    }

    private fun awaitDone(deadline: Long, poll: (Long) -> Boolean) {
        while (!cancelled()) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0 || poll(minOf(remaining, 100))) return
        }
    }

    private fun <T> await(deadline: Long, poll: (Long) -> T?): T? {
        while (!cancelled()) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return null
            poll(minOf(remaining, 100))?.let { return it }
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
