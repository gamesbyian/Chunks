package io.github.gamesbyian.chunks.create

import android.content.Context
import android.util.AtomicFile
import io.github.gamesbyian.chunks.storage.writeDurableRecord
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException

/** Public form presets only. Not credentials, ownership, write authority or a saved verification. */
internal data class PublicPublisherProfile(val repository: String, val login: String, val label: String = "") {
    init {
        require(validLabel(label))
        require(repository.length <= 512 && PublicReleaseListing.editor(repository, null) != null)
        require(login.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,99}")))
    }
    fun sameAccount(other: PublicPublisherProfile) = repository == other.repository && login == other.login

    companion object {
        fun validLabel(value: String) = value.length <= 64 && value == value.trim() && value.none {
            it.isISOControl() || it.category in setOf(CharCategory.FORMAT, CharCategory.LINE_SEPARATOR,
                CharCategory.PARAGRAPH_SEPARATOR, CharCategory.SURROGATE)
        }
    }

    override fun toString() = "Public publisher profile"
}

internal object PublicPublisherProfiles {
    const val LIMIT = 12
    private const val NAMED = 0x43505002
    private const val V1 = 0x43505001
    @Volatile private var generation = Any()

    class Review internal constructor(private val observed: Any) {
        fun current(): Boolean = generation === observed
    }

    /** Begin from the exact saved profiles. Live callbacks only need the edit generation. */
    @Synchronized
    fun review(context: Context, expected: List<PublicPublisherProfile>): Review? =
        if (read(context) == expected) Review(generation) else null

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "public-publishers.bin"))

    @Synchronized
    fun read(context: Context): List<PublicPublisherProfile>? = try {
        val target = file(context)
        val input = try { target.openRead() } catch (_: FileNotFoundException) {
            if (target.baseFile.exists() || File(target.baseFile.path + ".bak").exists()) throw java.io.IOException()
            null
        }
        if (input == null) emptyList() else DataInputStream(input.buffered()).use { stream ->
            val version = stream.readInt()
            require(version == V1 || version == NAMED)
            val count = stream.readUnsignedByte()
            require(count <= LIMIT)
            List(count) { PublicPublisherProfile(stream.readUTF(), stream.readUTF(),
                if (version == NAMED) stream.readUTF() else "") }.also {
                require(it.distinctBy { row -> row.repository to row.login }.size == count && stream.read() == -1)
            }
        }
    } catch (_: Exception) { null }

    @Synchronized
    fun change(context: Context, before: List<PublicPublisherProfile>, profile: PublicPublisherProfile,
               save: Boolean, current: () -> Boolean): List<PublicPublisherProfile>? {
        if (!current() || read(context) != before || (if (save) before.any(profile::sameAccount) || before.size >= LIMIT else profile !in before)) return null
        return persist(context, if (save) before + profile else before - profile, current)
    }

    @Synchronized
    fun rename(context: Context, before: List<PublicPublisherProfile>, profile: PublicPublisherProfile,
               label: String, current: () -> Boolean): List<PublicPublisherProfile>? {
        if (!current() || !PublicPublisherProfile.validLabel(label) || profile !in before || read(context) != before) return null
        return persist(context, before.map { if (it == profile) it.copy(label = label) else it }, current)
    }

    private fun persist(context: Context, after: List<PublicPublisherProfile>,
                        current: () -> Boolean): List<PublicPublisherProfile>? {
        generation = Any()
        return try {
            val target = file(context)
            target.writeDurableRecord(beforeCommit = { check(current()) }) { out ->
                val named = after.any { it.label.isNotEmpty() }
                out.writeInt(if (named) NAMED else V1)
                out.writeByte(after.size)
                for (row in after) {
                    out.writeUTF(row.repository)
                    out.writeUTF(row.login)
                    if (named) out.writeUTF(row.label)
                }
            }
            read(context)?.takeIf { it == after }
        } catch (_: Exception) { null }
    }
}
