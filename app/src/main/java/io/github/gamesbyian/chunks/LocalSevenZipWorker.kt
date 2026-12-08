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
            if (code != VERIFY && code != RETIRE && code != DECODE_OUTPUT) return super.onTransact(code, data, reply, flags)
            if (!Process.isIsolated()) return false
            data.enforceInterface(DESCRIPTOR)
            if (code == RETIRE) {
                if (data.dataAvail() == 0) Process.killProcess(Process.myPid())
                return true
            }
            if (reply == null || !used.compareAndSet(false, true)) return false
            Executors.newSingleThreadScheduledExecutor().schedule(
                { Process.killProcess(Process.myPid()) }, 25, TimeUnit.SECONDS
            )
            val password = data.createCharArray()
            val volumes = mutableListOf<ParcelFileDescriptor>()
            var output: ParcelFileDescriptor? = null
            val result = try {
                val count = data.readInt()
                require(password != null && password.size <= MAX_PASSWORD && count in 1..SevenZipVolumeReview.MAX_VOLUMES)
                repeat(count) { volumes += ParcelFileDescriptor.CREATOR.createFromParcel(data) }
                val selection = if (code == DECODE_OUTPUT) {
                    val path = requireNotNull(data.readString())
                    val bytes = data.readLong()
                    require(FLAT_MEMBER.matches(path) && !path.endsWith('.') &&
                        bytes in 1..LocalArchiveOutputManifest.MAX_OUTPUT_BYTES)
                    output = ParcelFileDescriptor.CREATOR.createFromParcel(data)
                    MemberSelection(path, bytes)
                } else null
                require(data.dataAvail() == 0)
                verify(volumes, password, output, selection)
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
            reply.writeString(result)
            return true
        }
    }

    override fun onBind(intent: Intent?): IBinder = endpoint

    private data class MemberSelection(val path: String, val bytes: Long)

    private fun verify(
        volumes: List<ParcelFileDescriptor>, password: CharArray, output: ParcelFileDescriptor?,
        selection: MemberSelection?
    ): String? {
        var total = 0L
        var firstBytes = 0L
        val identities = HashSet<Pair<Long, Long>>()
        for ((index, volume) in volumes.withIndex()) {
            val fd = volume.fileDescriptor
            val stat = Os.fstat(fd)
            val mode = Os.fcntlInt(fd, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE
            if (index == 0) firstBytes = stat.st_size
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 0L || mode != OsConstants.O_RDONLY ||
                !identities.add(stat.st_dev to stat.st_ino) || stat.st_size !in 1..firstBytes ||
                stat.st_size > SevenZipVolumeReview.MAX_BYTES - total ||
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
        val channels = mutableListOf<SeekableByteChannel>()
        try {
            for (volume in volumes) {
                val channel = ParcelFileDescriptor.AutoCloseInputStream(volume).channel
                channels += channel
                channel.position(0)
            }
            return MultiReadOnlySeekableByteChannel(channels).use { joined ->
                if (output == null) verifyMembers(joined, total, password, null, null)
                else ParcelFileDescriptor.AutoCloseOutputStream(output).use { writer ->
                    verifyMembers(joined, total, password, requireNotNull(selection), writer)
                }
            }
        } finally {
            channels.asReversed().forEach {
                try { it.close() } catch (_: IOException) { }
            }
        }
    }

    private fun verifyMembers(
        channel: SeekableByteChannel, inputBytes: Long, password: CharArray, selection: MemberSelection?,
        output: OutputStream?
    ): String? {
        val builder = SevenZFile.builder().setSeekableByteChannel(channel)
            .setMaxMemoryLimitKiB(32 * 1024).setTryToRecoverBrokenArchives(false)
        if (password.isNotEmpty()) builder.setPassword(password)
        return builder.get().use { archive ->
            val members = archive.entries.take(MAX_REVIEW_MEMBERS + 1)
            if (members.size !in 1..MAX_REVIEW_MEMBERS) return null
            val selected = selection?.let { target ->
                members.singleOrNull { it.name == target.path && it.size == target.bytes } ?: return null
            }
            val wire = StringBuilder()
            var selectedRow: String? = null
            var remaining = LocalArchiveOutputManifest.MAX_OUTPUT_BYTES
            for (member in members) {
                val row = verifyMember(archive, member, remaining, output.takeIf { member === selected }) ?: return null
                wire.append(row)
                if (member === selected) selectedRow = row
                remaining -= member.size
            }
            if (channel.size() != inputBytes) return null
            val fullManifest = wire.toString()
            if (LocalArchiveOutputManifest.parse(fullManifest, LocalArchiveOutputManifest.MAX_OUTPUT_BYTES) == null)
                return null
            if (selection == null) fullManifest else selectedRow
        }
    }

    private fun verifyMember(archive: SevenZFile, member: SevenZArchiveEntry, budget: Long, output: OutputStream?): String? {
        val attributes = member.windowsAttributes
        val unixType = (attributes ushr 16) and 0xf000
        val name = member.name ?: return null
        val size = member.size
        if (member.isDirectory || member.isAntiItem || !member.hasStream() || !member.hasWindowsAttributes ||
            attributes and 0x8000 == 0 || unixType != 0x8000 || !member.hasCrc ||
            size !in 1..budget ||
            !FLAT_MEMBER.matches(name) || name.endsWith('.')) return null
        val digest = MessageDigest.getInstance("SHA-256")
        val crc = CRC32()
        val buffer = ByteArray(8192)
        var read = 0L
        archive.getInputStream(member).use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                if (count <= 0 || count > size - read) return null
                digest.update(buffer, 0, count)
                crc.update(buffer, 0, count)
                output?.write(buffer, 0, count)
                read += count
            }
        }
        if (read != size || crc.value != member.crcValue) return null
        val hex = digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        return "$size:$name:$hex\n"
    }

    internal companion object {
        const val DESCRIPTOR = "io.github.gamesbyian.chunks.LocalSevenZipVerifier"
        const val VERIFY = IBinder.FIRST_CALL_TRANSACTION
        const val RETIRE = VERIFY + 1
        const val DECODE_OUTPUT = RETIRE + 1
        const val MAX_PASSWORD = 128
        const val MAX_REVIEW_MEMBERS = 8
        private val FLAT_MEMBER = Regex("[A-Za-z0-9_.-]{1,128}")
    }
}

internal object LocalSevenZipAndroidWorker {
    fun verify(
        context: Context, volumes: List<LocalArchiveDiskStage.ReadOnlyVolume>, password: CharArray,
        cancelled: () -> Boolean
    ): List<LocalArchiveOutputManifest.Member>? {
        val manifest = request(context, volumes, password, cancelled) ?: return null
        return LocalArchiveOutputManifest.parse(manifest, LocalArchiveOutputManifest.MAX_OUTPUT_BYTES)
            ?.members?.takeIf { members ->
                members.size <= LocalSevenZipWorkerService.MAX_REVIEW_MEMBERS &&
                    members.all { it.size > 0 && '/' !in it.path }
            }
    }

    fun decodeAndRetire(
        context: Context, volumes: List<LocalArchiveDiskStage.ReadOnlyVolume>, password: CharArray, cancelled: () -> Boolean,
        output: ParcelFileDescriptor, budget: Long, selectedPath: String
    ): String? = request(context, volumes, password, cancelled, output, budget, selectedPath)

    private fun request(
        context: Context, volumes: List<LocalArchiveDiskStage.ReadOnlyVolume>, password: CharArray, cancelled: () -> Boolean,
        output: ParcelFileDescriptor? = null, budget: Long = LocalArchiveOutputManifest.MAX_OUTPUT_BYTES,
        selectedPath: String? = null
    ): String? {
        if (volumes.size !in 1..SevenZipVolumeReview.MAX_VOLUMES ||
            password.size > LocalSevenZipWorkerService.MAX_PASSWORD ||
            budget !in 1..LocalArchiveOutputManifest.MAX_OUTPUT_BYTES) return null
        return LocalArchiveWorkerSession(context, LocalSevenZipWorkerService::class.java,
            LocalSevenZipWorkerService.DESCRIPTOR, LocalSevenZipWorkerService.RETIRE, cancelled).attempt { endpoint ->
            val input = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                input.writeInterfaceToken(LocalSevenZipWorkerService.DESCRIPTOR)
                input.writeCharArray(password)
                input.writeInt(volumes.size)
                volumes.forEach { it.descriptor.writeToParcel(input, 0) }
                val code = if (output == null) LocalSevenZipWorkerService.VERIFY else {
                    input.writeString(requireNotNull(selectedPath))
                    input.writeLong(budget)
                    output.writeToParcel(input, 0)
                    LocalSevenZipWorkerService.DECODE_OUTPUT
                }
                if (!endpoint.transact(code, input, reply, 0)) return@attempt null
                reply.readException()
                val uid = reply.readInt()
                val pid = reply.readInt()
                if (uid <= 0 || uid == Process.myUid() || pid <= 0 || pid == Process.myPid()) return@attempt null
                val manifest = reply.readString() ?: return@attempt null
                manifest.takeIf { reply.dataAvail() == 0 && it.length in 1..LocalArchiveOutputManifest.MAX_WIRE_BYTES }
            } finally {
                reply.recycle()
                input.recycle()
            }
        }
    }
}
