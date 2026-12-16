package io.github.gamesbyian.chunks

import android.content.Context
import android.util.AtomicFile
import io.github.gamesbyian.chunks.LocalCompletionWatches.Rule
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID

/** Inert presets for device completion and engine errors. No names, job identifiers, grants or recipients. */
internal object LocalCompletionTemplates {
    const val LIMIT = 12
    private const val EVENT_FORMAT = 0x43540102
    private const val FORMAT = 0x43540101
    data class Template(val id: UUID, val rule: Rule) {
        init { require(rule.name == Rule.SUGGESTED_NAME) }
    }

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "completion-templates.bin"))

    // All AtomicFile access shares this monitor, including reads during a concurrent rename.
    @Synchronized
    fun read(context: Context): List<Template>? = guarded(context) { readFile(file(context)) }

    @Synchronized
    fun save(context: Context, expected: List<Template>, draft: Rule): List<Template>? {
        val rule = draft.copy(name = Rule.SUGGESTED_NAME)
        if (expected.size >= LIMIT || expected.any { it.rule == rule }) return null
        return replace(context, expected, expected + Template(UUID.randomUUID(), rule))
    }

    @Synchronized
    fun edit(context: Context, expected: List<Template>, original: Template, draft: Rule): List<Template>? {
        val rule = draft.copy(name = Rule.SUGGESTED_NAME)
        if (original.rule.onError != draft.onError || original !in expected || expected.any { it.rule == rule }) return null
        return replace(context, expected, expected.map { if (it == original) it.copy(rule = rule) else it })
    }

    @Synchronized
    fun remove(context: Context, expected: List<Template>, row: Template): List<Template>? =
        if (row in expected) replace(context, expected, expected - row) else null

    private fun replace(context: Context, expected: List<Template>, next: List<Template>) = guarded(context) {
        val file = file(context)
        if (readFile(file) != expected || !LocalCompletionNotices.activityVisible(context)) return@guarded null
        val stream = file.startWrite()
        var finished = false
        try {
            val out = DataOutputStream(stream)
            val withEvent = next.any { it.rule.onError }
            out.writeInt(if (withEvent) EVENT_FORMAT else FORMAT)
            out.writeByte(next.size)
            for ((id, rule) in next) {
                out.writeLong(id.mostSignificantBits)
                out.writeLong(id.leastSignificantBits)
                out.writeByte(when (rule.match) {
                    Rule.Match.ALL -> 0
                    Rule.Match.ANY -> 1
                    Rule.Match.NONE -> 2
                })
                out.writeBoolean(rule.requireCharging)
                out.writeBoolean(rule.requireUnmetered)
                out.writeBoolean(rule.requireWifi)
                out.writeByte(rule.minimumBatteryPercent ?: 0)
                out.writeBoolean(rule.offerHandoff)
                if (withEvent) out.writeBoolean(rule.onError)
            }
            out.flush()
            stream.fd.sync()
            file.finishWrite(stream)
            finished = true
        } finally {
            if (!finished) file.failWrite(stream)
        }
        readFile(file).takeIf { it == next }
    }

    private inline fun guarded(context: Context, block: () -> List<Template>?): List<Template>? = try {
        if (LocalCompletionNotices.activityVisible(context)) block() else null
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun readFile(file: AtomicFile): List<Template> {
        val stream = try {
            file.openRead()
        } catch (missing: FileNotFoundException) {
            if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) throw missing
            return emptyList()
        }
        return DataInputStream(stream).use { input ->
            val version = input.readInt()
            require(version == FORMAT || version == EVENT_FORMAT)
            val count = input.readUnsignedByte()
            require(count <= LIMIT)
            fun flag() = input.readUnsignedByte().also { require(it <= 1) } == 1
            val rows = List(count) {
                val id = UUID(input.readLong(), input.readLong())
                val match = when (input.readUnsignedByte()) {
                    0 -> Rule.Match.ALL
                    1 -> Rule.Match.ANY
                    2 -> Rule.Match.NONE
                    else -> throw IOException("Unknown condition group")
                }
                Template(id, Rule(Rule.SUGGESTED_NAME, flag(), flag(), flag(), match,
                    input.readUnsignedByte().takeUnless { it == 0 }, flag(), onError = version == EVENT_FORMAT && flag()))
            }
            require(input.read() == -1 && rows.distinctBy { it.id }.size == count &&
                rows.distinctBy { it.rule }.size == count)
            rows
        }
    }
}
