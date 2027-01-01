package io.github.gamesbyian.chunks

import android.content.Context
import android.util.AtomicFile
import io.github.gamesbyian.chunks.rpc.ClientPostWritePendingException
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.ClientWriteUncertainException
import io.github.gamesbyian.chunks.rpc.DaemonProblem
import io.github.gamesbyian.chunks.rpc.RpcFault
import io.github.gamesbyian.chunks.rpc.RpcHttpStatusException
import io.github.gamesbyian.chunks.rpc.SignInProblem
import io.github.gamesbyian.chunks.rpc.TransportFailure
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException

/**
 * Background work that failed where nobody was looking. Each record is two fixed words, a count and the last time, so no
 * name, hash, path, address, account or message can be kept. It says that a step failed, never what it may do next.
 * People see it only in [DiagnosticSummary], which they review before copying.
 */
internal object BackgroundFaults {
    enum class Step(val code: String) {
        LOCAL_SPEED_CALENDAR("device.speed-calendar"), LOCAL_INVENTORY("device.transfer-list"),
        LOCAL_NOTICES("device.completion-notices"), LOCAL_DELIVERY("device.folder-delivery"), LOCAL_ARCHIVES("device.archives"), LOCAL_ORDER("device.finish-in-order"),
        LOCAL_SEEDING("device.seeding-rules"), LOCAL_STORAGE("device.low-storage-hold"), LOCAL_PEER_BLOCKS("device.peer-blocks"),
        LOCAL_DATA_WARNING("device.data-warning"), LOCAL_DATA_LIMIT("device.data-limit"), LOCAL_CONDITIONS("device.conditions"),
        LOCAL_RETRY("device.error-retry"), LOCAL_SAVE("device.save-state"),
        CLIENT_FEEDS("client.feeds"), CLIENT_HANDOFF("client.completion-handoff"), CLIENT_COPIES("client.standing-copies"),
        CLIENT_STALL("client.stall-recovery"), CLIENT_LIMITS("client.timed-limits"), CLIENT_ROUTES("client.route-permissions"),
        CLIENT_ORDER("client.finish-in-order"), CLIENT_SEEDING("client.seeding-rules"), CLIENT_RULES("client.rules"),
        CLIENT_CHECK("client.background-check")
    }

    enum class Kind(val code: String) {
        TIMEOUT("timeout"), NETWORK("network"), SECURE_CONNECTION("secure-connection"), SIGN_IN("sign-in"),
        CLIENT_ERROR("client-error"), REFUSED("refused"), UNCONFIRMED("unconfirmed"), PERMISSION("permission"),
        STORAGE("storage"), READ_WRITE("read-write"), STATE("state"), ARGUMENT("argument"), OTHER("other");

        companion object {
            /** From the class of [failure] and its causes, at most 8 deep. A message is never read. */
            fun of(failure: Throwable): Kind {
                var current: Throwable? = failure
                repeat(8) {
                    val now = current ?: return@repeat
                    when (now) {
                        is TimeoutCancellationException -> return TIMEOUT
                        is SignInProblem -> return SIGN_IN
                        is ClientWriteUncertainException, is ClientPostWritePendingException -> return UNCONFIRMED
                        is ClientRefusedException -> return REFUSED
                        is DaemonProblem, is RpcFault, is RpcHttpStatusException -> return CLIENT_ERROR
                        is SecurityException -> return PERMISSION
                        is android.database.SQLException, is android.system.ErrnoException, is FileNotFoundException -> return STORAGE
                    }
                    current = now.cause
                }
                when (TransportFailure.stageOf(failure)) {
                    TransportFailure.Stage.TIMEOUT -> return TIMEOUT
                    TransportFailure.Stage.TLS, TransportFailure.Stage.TLS_CERTIFICATE, TransportFailure.Stage.TLS_CHANGED ->
                        return SECURE_CONNECTION
                    TransportFailure.Stage.UNKNOWN -> if (failure is TransportFailure) return NETWORK
                    else -> return NETWORK
                }
                return when (failure) {
                    is IOException -> READ_WRITE
                    is IllegalStateException -> STATE
                    is IllegalArgumentException -> ARGUMENT
                    else -> OTHER
                }
            }
        }
    }

    data class Entry(val step: Step, val kind: Kind, val count: Int, val last: Long)

    /** One file, one entry per step and kind, and nothing older than a week. */
    class Log(internal val file: File, private val now: () -> Long = System::currentTimeMillis) {
        private val entries = LinkedHashMap<Pair<Step, Kind>, Entry>()
        private var loaded = false
        private var savedAt = 0L

        @Synchronized fun record(step: Step, kind: Kind) {
            load()
            val at = now()
            val previous = entries[step to kind]?.takeIf { it.fresh(at) }
            entries[step to kind] = Entry(step, kind, ((previous?.count ?: 0) + 1).coerceAtMost(MAX_COUNT), at)
            // A step can fail every second. What is new is kept at once, a repeat at most once a minute.
            if (previous == null || at - savedAt !in 0 until SAVE_EVERY_MS) save(at)
        }

        @Synchronized fun read(): List<Entry> {
            load()
            val at = now()
            return entries.values.filter { it.fresh(at) }.sortedByDescending { it.last }
        }

        private fun Entry.fresh(at: Long) = last in at - KEEP_MS..at + CLOCK_SLACK_MS

        private fun load() {
            if (loaded) return
            loaded = true
            val text = try { AtomicFile(file).readFully() } catch (_: IOException) { return }
            if (text.size > MAX_BYTES) return
            for (line in text.toString(Charsets.US_ASCII).lineSequence()) {
                val part = line.split(' ')
                if (part.size != 4) continue
                val step = Step.entries.firstOrNull { it.code == part[0] } ?: continue
                val kind = Kind.entries.firstOrNull { it.code == part[1] } ?: continue
                val count = part[2].toIntOrNull()?.takeIf { it in 1..MAX_COUNT } ?: continue
                entries[step to kind] = Entry(step, kind, count, part[3].toLongOrNull() ?: continue)
            }
        }

        private fun save(at: Long) {
            savedAt = at
            entries.values.removeIf { !it.fresh(at) }
            val target = AtomicFile(file)
            val out = try { target.startWrite() } catch (_: IOException) { return }
            try {
                out.write(entries.values.joinToString("") { "${it.step.code} ${it.kind.code} ${it.count} ${it.last}\n" }
                    .toByteArray(Charsets.US_ASCII))
                target.finishWrite(out)
            } catch (_: IOException) { target.failWrite(out) }
        }
    }

    private const val KEEP_MS = 7L * 24 * 60 * 60_000
    private const val CLOCK_SLACK_MS = 60_000L
    private const val SAVE_EVERY_MS = 60_000L
    private const val MAX_COUNT = 1_000_000
    private const val MAX_BYTES = 64 * 1024
    private val lane = Dispatchers.IO.limitedParallelism(1)
    @Volatile private var shared: Log? = null

    fun log(context: Context): Log {
        val file = File(context.applicationContext.noBackupFilesDir, "background-faults-v1")
        return shared?.takeIf { it.file == file } ?: synchronized(this) {
            shared?.takeIf { it.file == file } ?: Log(file).also { shared = it }
        }
    }

    /** Returns at once and never throws. Work that was told to stop did not fail. */
    fun note(context: Context, step: Step, failure: Throwable) {
        if (failure is CancellationException && failure !is TimeoutCancellationException || failure is InterruptedException) return
        val kind = Kind.of(failure)
        val app = context.applicationContext ?: context
        lane.dispatch(EmptyCoroutineContext) {
            try { log(app).record(step, kind) } catch (_: Exception) { /* A record must not become a second failure. */ }
        }
    }

    private val minute = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT).withZone(ZoneOffset.UTC)

    fun line(entry: Entry): String =
        "${entry.step.code}: ${entry.kind.code} x${entry.count}, last ${minute.format(Instant.ofEpochMilli(entry.last))} UTC"
}
