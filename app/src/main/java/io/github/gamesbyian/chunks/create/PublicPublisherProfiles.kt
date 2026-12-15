package io.github.gamesbyian.chunks.create

import android.content.Context
import android.util.AtomicFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException

/** Public form presets only. Not credentials, ownership, write authority or a saved verification. */
internal data class PublicPublisherProfile(val repository: String, val login: String) {
    init {
        require(repository.length <= 512 && PublicReleaseListing.editor(repository, null) != null)
        require(login.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,99}")))
    }
    override fun toString() = "Public publisher profile"
}

internal object PublicPublisherProfiles {
    const val LIMIT = 12
    private const val V1 = 0x43505001
    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "public-publishers.bin"))

    @Synchronized
    fun read(context: Context): List<PublicPublisherProfile>? = try {
        val target = file(context)
        val input = try { target.openRead() } catch (_: FileNotFoundException) {
            if (target.baseFile.exists()) throw java.io.IOException()
            null
        }
        if (input == null) emptyList() else DataInputStream(input).use { stream ->
            require(stream.readInt() == V1)
            val count = stream.readUnsignedByte()
            require(count <= LIMIT)
            List(count) { PublicPublisherProfile(stream.readUTF(), stream.readUTF()) }.also {
                require(it.distinct().size == count && stream.read() == -1)
            }
        }
    } catch (_: Exception) { null }

    @Synchronized
    fun change(context: Context, before: List<PublicPublisherProfile>, profile: PublicPublisherProfile,
               save: Boolean, current: () -> Boolean): List<PublicPublisherProfile>? {
        if (!current() || read(context) != before || (profile in before) == save ||
            (save && before.size >= LIMIT)) return null
        val after = if (save) before + profile else before - profile
        return try {
            val target = file(context)
            val stream = target.startWrite()
            try {
                val out = DataOutputStream(stream)
                out.writeInt(V1)
                out.writeByte(after.size)
                for (row in after) {
                    out.writeUTF(row.repository)
                    out.writeUTF(row.login)
                }
                out.flush()
                stream.fd.sync()
                check(current())
                target.finishWrite(stream)
            } catch (failure: Exception) {
                target.failWrite(stream)
                throw failure
            }
            read(context)?.takeIf { it == after }
        } catch (_: Exception) { null }
    }
}
