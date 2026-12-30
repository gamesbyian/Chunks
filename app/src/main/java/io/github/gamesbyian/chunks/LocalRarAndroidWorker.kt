package io.github.gamesbyian.chunks

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean

/** App-owned one-attempt isolated decoder. The app never loads its native code. */
class LocalRarWorkerService : Service() {
    private val admitted = AtomicBoolean()

    private external fun decodeStage(legacy: Boolean, bytes: Long, roster: IntArray, output: Int, password: ByteArray?): String?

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
            val retirement = LocalArchiveDecodeTime.Backstop()
            val descriptors = ArrayList<ParcelFileDescriptor>()
            val manifest = try {
                val legacy = data.readInt().also { require(it in 0..1) } == 1
                val budget = data.readLong()
                val count = data.readInt()
                require(count in 1..LocalArchiveOutputManifest.MAX_RAR_VOLUMES &&
                    budget in 1..LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES)
                repeat(count + 1) { descriptors += ParcelFileDescriptor.CREATOR.createFromParcel(data) }
                // Extend the backstop to the decode allowance for these exact inputs.
                val input = descriptors.take(count).sumOf { it.statSize.also { size -> require(size > 0) } }
                retirement.extend(input, budget)
                require(data.dataAvail() in 4..68)
                val password = data.createByteArray()
                try {
                    check(data.dataAvail() == 0)
                    require(password == null || (password.size in 1..64 && password.all { it.toInt() in 32..126 }))
                    System.loadLibrary("chunks_rar_worker")
                    decodeStage(legacy, budget, IntArray(count) { descriptors[it].fd }, descriptors.last().fd, password)
                } finally { password?.fill(0) }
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
    }
}

/** Blocks only on the caller's worker thread. A result requires independent Binder death. */
internal class LocalRarAndroidWorker(
    private val context: Context, private val password: ByteArray? = null, private val cancelled: () -> Boolean
) : LocalRarDownloadsExtraction.Worker {
    data class Reply internal constructor(val accepted: Boolean, val manifest: String? = null)

    companion object {
        /** Only a build with the app-worker overlay can offer extraction controls. */
        fun packaged(context: Context): Boolean = try {
            context.assets.open("unrar-worker-LICENSE.txt").use { it.read() >= 0 }
        } catch (_: java.io.IOException) { false }
    }

    override fun decodeAndRetire(
        legacyNumbering: Boolean, input: List<ArchiveReadOnlyVolume>,
        output: ParcelFileDescriptor, outputBudget: Long
    ): String? = decodeAttempt(legacyNumbering, input, output, outputBudget)?.manifest

    /** A null reply means there was no trustworthy observation. A retired worker can explicitly refuse. */
    fun decodeAttempt(
        legacyNumbering: Boolean, input: List<ArchiveReadOnlyVolume>,
        output: ParcelFileDescriptor, outputBudget: Long, onDispatch: (Long) -> Unit = {}
    ): Reply? {
        if (Looper.myLooper() == Looper.getMainLooper() || cancelled() || Thread.currentThread().isInterrupted ||
            input.size !in 1..LocalArchiveOutputManifest.MAX_RAR_VOLUMES ||
            outputBudget !in 1..LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES) return null
        val allowance = LocalArchiveDecodeTime.parentMs(input.sumOf { it.size }, outputBudget)
        return LocalArchiveWorkerSession(context, LocalRarWorkerService::class.java,
            LocalRarWorkerService.INTERFACE, LocalRarWorkerService.RETIRE, cancelled, allowance, onDispatch).attempt { endpoint ->
            send(endpoint, legacyNumbering, input, output, outputBudget)
        }?.takeIf { it.accepted }
    }

    private fun send(
        endpoint: IBinder, legacy: Boolean, volumes: List<ArchiveReadOnlyVolume>,
        output: ParcelFileDescriptor, budget: Long
    ): Reply {
        val input = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            input.writeInterfaceToken(LocalRarWorkerService.INTERFACE)
            input.writeInt(if (legacy) 1 else 0)
            input.writeLong(budget)
            input.writeInt(volumes.size)
            volumes.forEach { it.descriptor.writeToParcel(input, 0) }
            output.writeToParcel(input, 0)
            input.writeByteArray(password)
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

}
