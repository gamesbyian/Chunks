package io.github.gamesbyian.chunks

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import io.github.gamesbyian.chunks.model.SevenZipVolumeReview
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.utils.MultiReadOnlySeekableByteChannel

/** One private isolated decode using anonymous read-only inputs and an optional write-only stage. */
class LocalSevenZipWorkerService : Service() {
    private val used = AtomicBoolean()

    private val endpoint = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != VERIFY && code != RETIRE && code != DECODE_OUTPUT && code != DECODE_ALL)
                return super.onTransact(code, data, reply, flags)
            if (!Process.isIsolated()) return false
            data.enforceInterface(DESCRIPTOR)
            if (code == RETIRE) {
                if (data.dataAvail() == 0) Process.killProcess(Process.myPid())
                return true
            }
            if (reply == null || !used.compareAndSet(false, true)) return false
            // Setup only; extended once the declared output is known (see [extend]).
            setup = retirement.schedule({ Process.killProcess(Process.myPid()) }, WORKER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val password = data.createCharArray()
            val volumes = mutableListOf<ParcelFileDescriptor>()
            var output: ParcelFileDescriptor? = null
            val result = try {
                val count = data.readInt()
                require(password != null && password.size <= MAX_PASSWORD && count in 1..SevenZipVolumeReview.MAX_LARGE_VOLUMES)
                repeat(count) { volumes += ParcelFileDescriptor.CREATOR.createFromParcel(data) }
                val budget = data.readLong()
                require(budget in 1..LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES)
                val selection = if (code == DECODE_OUTPUT) {
                    val path = requireNotNull(data.readString())
                    val bytes = data.readLong()
                    require(memberName(path) && bytes in 0..budget)
                    output = ParcelFileDescriptor.CREATOR.createFromParcel(data)
                    MemberSelection(path, bytes)
                } else {
                    // Every member, in archive order, within the whole-archive budget.
                    if (code == DECODE_ALL) output = ParcelFileDescriptor.CREATOR.createFromParcel(data)
                    null
                }
                require(data.dataAvail() == 0)
                verify(volumes, password, output, selection, budget)
            } catch (_: Exception) {
                null
            } catch (_: LinkageError) {
                null
            } finally {
                password?.fill('\u0000')
                try { output?.close() } catch (_: IOException) { }
                volumes.asReversed().forEach {
                    try { it.close() } catch (_: IOException) { }
                }
            }
            reply.writeNoException()
            reply.writeInt(Process.myUid())
            reply.writeInt(Process.myPid())
            // A save names its one row, then the whole archive's manifest it was checked within.
            reply.writeString(if (code == DECODE_OUTPUT) result?.second else result?.first)
            if (code == DECODE_OUTPUT) reply.writeString(result?.first)
            return true
        }
    }

    override fun onBind(intent: Intent?): IBinder = endpoint

    private val retirement = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var setup: java.util.concurrent.ScheduledFuture<*>? = null

    /** Replaces the setup timer once, sized from actual input and declared output at a 2 MiB/s floor. */
    private fun extend(inputBytes: Long, outputBytes: Long, keyDerivations: Int = 0) {
        val pending = setup ?: return
        setup = null
        retirement.schedule({ Process.killProcess(Process.myPid()) },
            WORKER_TIMEOUT_MS + LocalArchiveOutputManifest.decodeSeconds(inputBytes, outputBytes) * 1000 +
                keyDerivations * 2_000L, TimeUnit.MILLISECONDS)
        pending.cancel(false)
    }

    internal data class MemberSelection(val path: String, val bytes: Long)

    private fun verify(
        volumes: List<ParcelFileDescriptor>, password: CharArray, output: ParcelFileDescriptor?,
        selection: MemberSelection?, budget: Long
    ): Pair<String, String?>? {
        var total = 0L
        var firstBytes = 0L
        val identities = HashSet<Pair<Long, Long>>()
        for ((index, volume) in volumes.withIndex()) {
            val fd = volume.fileDescriptor
            val stat = Os.fstat(fd)
            val mode = Os.fcntlInt(fd, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE
            if (index == 0) firstBytes = stat.st_size
            // A private copy is unlinked; a completed volume pinned in place keeps its single link.
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink > 1L || mode != OsConstants.O_RDONLY ||
                !identities.add(stat.st_dev to stat.st_ino) || stat.st_size !in 1..firstBytes ||
                stat.st_size > SevenZipVolumeReview.MAX_LARGE_BYTES - total ||
                (index != volumes.lastIndex && stat.st_size != firstBytes)) return null
            total += stat.st_size
        }
        if (output != null) {
            val fd = output.fileDescriptor
            val stat = Os.fstat(fd)
            val mode = Os.fcntlInt(fd, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 0L || mode != OsConstants.O_WRONLY ||
                stat.st_size != 0L || (stat.st_dev to stat.st_ino) in identities) return null
        }
        val lastBytes = volumes.last().statSize
        val channels = mutableListOf<SeekableByteChannel>()
        try {
            for (volume in volumes) {
                val channel = ParcelFileDescriptor.AutoCloseInputStream(volume).channel
                channels += channel
                channel.position(0)
            }
            return MultiReadOnlySeekableByteChannel(channels).use { joined ->
                // A volume the archive never reaches is not part of it, however it is numbered.
                if (volumes.size > 1 && archiveEnd(joined).let { it == null || it <= total - lastBytes }) return null
                if (output == null) verifyMembers(joined, total, password, null, null, budget)
                else ParcelFileDescriptor.AutoCloseOutputStream(output).use { writer ->
                    verifyMembers(joined, total, password, selection, writer, budget)
                }
            }
        } finally {
            channels.asReversed().forEach {
                try { it.close() } catch (_: IOException) { }
            }
        }
    }

    /** Where the archive's own start header says its end header stops. */
    private fun archiveEnd(channel: SeekableByteChannel): Long? {
        val start = java.nio.ByteBuffer.allocate(32).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        channel.position(0)
        while (start.hasRemaining()) if (channel.read(start) < 0) return null
        channel.position(0)
        val offset = start.getLong(12)
        val length = start.getLong(20)
        return if (offset < 0 || length < 0 || offset > Long.MAX_VALUE - 32 - length) null else 32 + offset + length
    }

    internal fun verifyMembers(
        channel: SeekableByteChannel, inputBytes: Long, password: CharArray, selection: MemberSelection?,
        output: OutputStream?, budget: Long
    ): Pair<String, String?>? {
        val builder = SevenZFile.builder().setSeekableByteChannel(channel)
            .setMaxMemoryLimitKiB(memoryLimitKiB()).setTryToRecoverBrokenArchives(false)
        if (password.isNotEmpty()) builder.setPassword(password)
        return builder.get().use { archive ->
            val members = ArrayList<SevenZArchiveEntry>()
            var selected: SevenZArchiveEntry? = null
            var declared = 0L
            for ((index, entry) in archive.entries.withIndex()) {
                if (index >= MAX_ENTRIES) return null
                // Directory entries carry no bytes and create nothing.
                if (entry.isDirectory && !entry.hasStream()) continue
                if (members.size == LocalArchiveOutputManifest.MAX_MEMBERS || entry.size !in 0..(budget - declared))
                    return null
                declared += entry.size
                members += entry
                if (selection != null && entry.name == selection.path && entry.size == selection.bytes) {
                    if (selected != null) return null
                    selected = entry
                }
            }
            if (members.isEmpty() || selection != null && selected == null) return null
            // Each encrypted folder repeats the AES key derivation.
            extend(inputBytes, declared, if (password.isNotEmpty()) members.size else 0)
            val reader = MemberReader(archive)
            val wire = StringBuilder()
            var selectedRow: String? = null
            // One forward pass: opening members by entry would unpack a solid block again for each of them.
            for (member in members) {
                var entry = archive.nextEntry
                while (entry != null && entry !== member) {
                    if (!entry.isDirectory || entry.hasStream()) return null
                    entry = archive.nextEntry
                }
                if (entry == null) return null
                val row = reader.verify(member,
                    output.takeIf { selection == null || member === selected }) ?: return null
                wire.append(row)
                if (member === selected) selectedRow = row
            }
            if (channel.size() != inputBytes) return null
            val fullManifest = wire.toString()
            if (LocalArchiveOutputManifest.parse(fullManifest, budget) == null)
                return null
            fullManifest to (if (selection == null) null else selectedRow ?: return null)
        }
    }

    private class MemberReader(private val archive: SevenZFile) {
        private val digest = MessageDigest.getInstance("SHA-256")
        private val crc = CRC32()
        private val buffer = ByteArray(64 * 1024)

        fun verify(member: SevenZArchiveEntry, output: OutputStream?): String? {
            val attributes = member.windowsAttributes
            val unixType = (attributes ushr 16) and 0xf000
            val name = member.name ?: return null
            val size = member.size
            // Archives made on Windows carry no Unix type; reparse points (links) and directories are refused,
            // and a Unix type, when present, must be a regular file.
            if (member.isDirectory || member.isAntiItem || member.hasStream() != (size > 0) || member.hasStream() && !member.hasCrc ||
                member.hasWindowsAttributes && (attributes and (FILE_ATTRIBUTE_DIRECTORY or FILE_ATTRIBUTE_REPARSE_POINT) != 0 ||
                    attributes and UNIX_EXTENSION != 0 && unixType != 0x8000) ||
                !memberName(name)) return null
            digest.reset()
            crc.reset()
            var read = 0L
            while (size > 0) {
                val count = archive.read(buffer)
                if (count == -1) break
                if (count <= 0 || count > size - read) return null
                digest.update(buffer, 0, count)
                crc.update(buffer, 0, count)
                output?.write(buffer, 0, count)
                read += count
            }
            if (read != size || size > 0 && crc.value != member.crcValue) return null
            val hex = digest.digest().toHexString()
            return "$size:${LocalArchiveOutputManifest.encodePath(name)}:$hex\n"
        }
    }

    internal companion object {
        const val DESCRIPTOR = "io.github.gamesbyian.chunks.LocalSevenZipVerifier"
        const val VERIFY = IBinder.FIRST_CALL_TRANSACTION
        const val RETIRE = VERIFY + 1
        const val DECODE_OUTPUT = RETIRE + 1
        const val DECODE_ALL = DECODE_OUTPUT + 1
        const val MAX_PASSWORD = 128
        const val MAX_REVIEW_MEMBERS = LocalArchiveOutputManifest.MAX_MEMBERS
        private const val MAX_ENTRIES = 4_096
        private const val WORKER_TIMEOUT_MS = 25_000L
        private const val FILE_ATTRIBUTE_DIRECTORY = 0x10
        private const val FILE_ATTRIBUTE_REPARSE_POINT = 0x400
        private const val UNIX_EXTENSION = 0x8000
        /** The parent parses the same rules again; the wire escapes every separator that could forge a row. */
        fun memberName(name: String): Boolean = LocalArchiveOutputManifest.validPath(name)

        /** LZMA dictionaries of large archives are big; bound by this isolated process's own heap. */
        private fun memoryLimitKiB(): Int =
            (Runtime.getRuntime().maxMemory() / 2 / 1024).coerceIn(32L * 1024, Int.MAX_VALUE.toLong()).toInt()
    }
}

internal object LocalSevenZipAndroidWorker {
    fun verify(
        context: Context, volumes: List<ArchiveReadOnlyVolume>, password: CharArray,
        cancelled: () -> Boolean
    ): List<LocalArchiveOutputManifest.Member>? {
        // Review writes nothing; the whole archive may declare up to the large limit.
        val budget = LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES
        val manifest = request(context, volumes, password, cancelled, budget = budget) ?: return null
        return LocalArchiveOutputManifest.parse(manifest, budget)
            ?.members?.takeIf { members ->
                members.size <= LocalSevenZipWorkerService.MAX_REVIEW_MEMBERS &&
                    members.all { LocalSevenZipWorkerService.memberName(it.path) }
            }
    }

    fun decodeAndRetire(
        context: Context, volumes: List<ArchiveReadOnlyVolume>, password: CharArray, cancelled: () -> Boolean,
        output: ParcelFileDescriptor, budget: Long, selected: LocalArchiveOutputManifest.Member,
        archiveBytes: Long = LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES,
        wholeManifest: (String) -> Unit = {}
    ): String? = request(context, volumes, password, cancelled, output, budget, selected, archiveBytes, wholeManifest)

    /** Every member of the archive in order; the reply is the whole manifest of what was written. */
    fun decodeAllAndRetire(
        context: Context, volumes: List<ArchiveReadOnlyVolume>, password: CharArray, cancelled: () -> Boolean,
        output: ParcelFileDescriptor, budget: Long
    ): String? = request(context, volumes, password, cancelled, output, budget)

    private fun request(
        context: Context, volumes: List<ArchiveReadOnlyVolume>, password: CharArray, cancelled: () -> Boolean,
        output: ParcelFileDescriptor? = null, budget: Long = LocalArchiveOutputManifest.MAX_OUTPUT_BYTES,
        selected: LocalArchiveOutputManifest.Member? = null,
        archiveBytes: Long = budget,
        wholeManifest: (String) -> Unit = {}
    ): String? {
        if (volumes.size !in 1..SevenZipVolumeReview.MAX_LARGE_VOLUMES ||
            password.size > LocalSevenZipWorkerService.MAX_PASSWORD ||
            budget !in 1..LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES ||
            selected != null && selected.size > budget ||
            archiveBytes !in budget..LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES) return null
        // The worker sizes its own deadline from the declared output; this is the outer backstop.
        val allowance = LocalRarAndroidWorker.allowanceMs(volumes.sumOf { it.size }, archiveBytes)
        return LocalArchiveWorkerSession(context, LocalSevenZipWorkerService::class.java,
            LocalSevenZipWorkerService.DESCRIPTOR, LocalSevenZipWorkerService.RETIRE, cancelled, allowance).attempt { endpoint ->
            val input = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                input.writeInterfaceToken(LocalSevenZipWorkerService.DESCRIPTOR)
                input.writeCharArray(password)
                input.writeInt(volumes.size)
                volumes.forEach { it.descriptor.writeToParcel(input, 0) }
                // Whole-archive output limit; a save also names the one member's exact size below.
                input.writeLong(archiveBytes)
                val code = when {
                    output == null -> LocalSevenZipWorkerService.VERIFY
                    selected == null -> {
                        output.writeToParcel(input, 0)
                        LocalSevenZipWorkerService.DECODE_ALL
                    }
                    else -> {
                        input.writeString(selected.path)
                        input.writeLong(selected.size)
                        output.writeToParcel(input, 0)
                        LocalSevenZipWorkerService.DECODE_OUTPUT
                    }
                }
                if (!endpoint.transact(code, input, reply, 0)) return@attempt null
                reply.readException()
                val uid = reply.readInt()
                val pid = reply.readInt()
                if (uid <= 0 || uid == Process.myUid() || pid <= 0 || pid == Process.myPid()) return@attempt null
                val manifest = reply.readString() ?: return@attempt null
                val whole = if (code != LocalSevenZipWorkerService.DECODE_OUTPUT) manifest
                    else reply.readString() ?: return@attempt null
                if (reply.dataAvail() != 0 || manifest.length !in 1..LocalArchiveOutputManifest.MAX_WIRE_BYTES ||
                    whole.length !in 1..LocalArchiveOutputManifest.MAX_WIRE_BYTES) return@attempt null
                if (code == LocalSevenZipWorkerService.DECODE_OUTPUT) wholeManifest(whole)
                manifest
            } finally {
                reply.recycle()
                input.recycle()
            }
        }
    }
}
