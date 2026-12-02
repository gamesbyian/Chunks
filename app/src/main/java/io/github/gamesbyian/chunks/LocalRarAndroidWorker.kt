package io.github.gamesbyian.chunks

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** App-owned one-attempt isolated decoder. The app never loads its native code. */
class LocalRarWorkerService : Service() {
    private val admitted = AtomicBoolean()

    private external fun decodeStage(legacy: Boolean, bytes: Int, roster: IntArray, output: Int): String?

    private val endpoint = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != DECODE && code != RETIRE) return super.onTransact(code, data, reply, flags)
            if (!Process.isIsolated()) return false
            data.enforceInterface(INTERFACE)
            if (code == RETIRE) {
                if (data.dataAvail() == 0) Process.killProcess(Process.myPid())
                return true
            }
            requireNotNull(reply)
            check(admitted.compareAndSet(false, true)) { "Archive worker already used" }
            // Backstop for loss of the parent while native work is still running.
            val retirement = Executors.newSingleThreadScheduledExecutor()
            retirement.schedule({ Process.killProcess(Process.myPid()) }, WORKER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val descriptors = ArrayList<ParcelFileDescriptor>()
            val manifest = try {
                val legacy = data.readInt().also { require(it in 0..1) } == 1
                val budget = data.readInt()
                val count = data.readInt()
                require(count in 2..32 && budget in 1..LocalArchiveOutputManifest.MAX_OUTPUT_BYTES.toInt())
                repeat(count + 1) { descriptors += ParcelFileDescriptor.CREATOR.createFromParcel(data) }
                check(data.dataAvail() == 0)
                System.loadLibrary("chunks_rar_worker")
                decodeStage(legacy, budget, IntArray(count) { descriptors[it].fd }, descriptors.last().fd)
            } catch (_: Exception) {
                null
            } catch (_: LinkageError) {
                null
            } finally {
                descriptors.asReversed().forEach { runCatching { it.close() } }
            }
            reply.writeNoException()
            reply.writeInt(Process.myUid())
            reply.writeInt(Process.myPid())
            reply.writeString(manifest)
            return true
        }
    }

    override fun onBind(intent: Intent?): IBinder = endpoint

    internal companion object {
        const val INTERFACE = "io.github.gamesbyian.chunks.LocalRarWorker"
        const val DECODE = IBinder.FIRST_CALL_TRANSACTION
        const val RETIRE = DECODE + 1
        private const val WORKER_TIMEOUT_MS = 25_000L
    }
}

/** Blocks only on the caller's worker thread. A result requires independent Binder death. */
internal class LocalRarAndroidWorker(
    private val context: Context, private val cancelled: () -> Boolean
) : LocalRarDownloadsExtraction.Worker {
    data class Reply internal constructor(val accepted: Boolean, val manifest: String? = null)

    companion object {
        /** Only a build with the app-worker overlay can offer extraction controls. */
        fun packaged(context: Context): Boolean = try {
            context.assets.open("unrar-worker-LICENSE.txt").use { it.read() >= 0 }
        } catch (_: java.io.IOException) { false }
    }

    override fun decodeAndRetire(
        legacyNumbering: Boolean, input: List<LocalArchiveDiskStage.ReadOnlyVolume>,
        output: ParcelFileDescriptor, outputBudget: Long
    ): String? = decodeAttempt(legacyNumbering, input, output, outputBudget)?.manifest

    /** A null reply means there was no trustworthy observation. A retired worker can explicitly refuse. */
    fun decodeAttempt(
        legacyNumbering: Boolean, input: List<LocalArchiveDiskStage.ReadOnlyVolume>,
        output: ParcelFileDescriptor, outputBudget: Long
    ): Reply? {
        if (Looper.myLooper() == Looper.getMainLooper() || cancelled() || Thread.currentThread().isInterrupted ||
            input.size !in 2..32 || outputBudget !in 1..LocalArchiveOutputManifest.MAX_OUTPUT_BYTES) return null
        val ready = ArrayBlockingQueue<IBinder>(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) { ready.offer(service) }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val app = context.applicationContext
        val bound = runCatching {
            app.bindService(Intent(app, LocalRarWorkerService::class.java), connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!bound) return null

        val thread = Executors.newSingleThreadExecutor { action ->
            Thread(action, "Chunks archive binder").apply { isDaemon = true }
        }
        try {
            val deadline = SystemClock.elapsedRealtime() + 20_000
            val endpoint = await(deadline) { ready.poll(it, TimeUnit.MILLISECONDS) } ?: return null
            val death = CountDownLatch(1)
            endpoint.linkToDeath({ death.countDown() }, 0)
            val reply = try {
                val request = thread.submit<Reply> {
                    send(endpoint, legacyNumbering, input, output, outputBudget.toInt())
                }
                await(deadline) { wait ->
                    try { request.get(wait, TimeUnit.MILLISECONDS) } catch (_: TimeoutException) { null }
                }
            } finally {
                retire(endpoint)
            }
            if (!death.await(5, TimeUnit.SECONDS) || cancelled()) return null
            return reply?.takeIf { it.accepted }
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

    private fun <T> await(deadline: Long, poll: (Long) -> T?): T? {
        while (!cancelled()) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return null
            poll(minOf(remaining, 100))?.let { return it }
        }
        return null
    }

    private fun send(
        endpoint: IBinder, legacy: Boolean, volumes: List<LocalArchiveDiskStage.ReadOnlyVolume>,
        output: ParcelFileDescriptor, budget: Int
    ): Reply {
        val input = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            input.writeInterfaceToken(LocalRarWorkerService.INTERFACE)
            input.writeInt(if (legacy) 1 else 0)
            input.writeInt(budget)
            input.writeInt(volumes.size)
            volumes.forEach { it.descriptor.writeToParcel(input, 0) }
            output.writeToParcel(input, 0)
            if (!endpoint.transact(LocalRarWorkerService.DECODE, input, reply, 0)) return Reply(false)
            reply.readException()
            val uid = reply.readInt()
            val pid = reply.readInt()
            if (uid <= 0 || uid == Process.myUid() || pid <= 0 || pid == Process.myPid()) return Reply(false)
            val manifest = reply.readString()
            return if (reply.dataAvail() == 0) Reply(true, manifest) else Reply(false)
        } finally {
            reply.recycle()
            input.recycle()
        }
    }

    private fun retire(endpoint: IBinder) {
        val message = Parcel.obtain()
        try {
            message.writeInterfaceToken(LocalRarWorkerService.INTERFACE)
            if (endpoint.isBinderAlive)
                endpoint.transact(LocalRarWorkerService.RETIRE, message, null, IBinder.FLAG_ONEWAY)
        } catch (_: android.os.RemoteException) {
            // The death recipient remains the authority on retirement.
        } finally {
            message.recycle()
        }
    }
}
