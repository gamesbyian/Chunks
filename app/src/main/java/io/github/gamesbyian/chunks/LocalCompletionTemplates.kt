package io.github.gamesbyian.chunks

import android.content.Context
import android.util.AtomicFile
import io.github.gamesbyian.chunks.LocalCompletionWatches.Rule
import io.github.gamesbyian.chunks.storage.writeDurableRecord
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import io.github.gamesbyian.chunks.l10n.tr

/** Inert presets. An optional selection fingerprint can restrict reuse but never authorize an action. */
internal object LocalCompletionTemplates {
    const val LIMIT = 12
    val revision = kotlinx.coroutines.flow.MutableStateFlow(0L)
    private const val HOURS_FORMAT = 0x43540107
    private const val RANGE_FORMAT = 0x43540106
    private const val SIZE_FORMAT = 0x43540105
    private const val MULTIPLE_FORMAT = 0x43540104
    private const val SCOPED_FORMAT = 0x43540103
    private const val EVENT_FORMAT = 0x43540102
    private const val FORMAT = 0x43540101
    data class Template(val id: UUID, val rule: Rule, val selection: String? = null) {
        init {
            require(rule.name == Rule.SUGGESTED_NAME)
            require(selection == null || selection.matches(Regex("[0-9a-f]{64}")))
        }
        fun accepts(current: Selection?) = selection == null || current?.fingerprint(id) == selection
        override fun toString() = "Download template"
    }

    // Session tokens change after engine restart. This hint is only for the new manual preview.
    class Selection(key: LocalCompletionWatches.Key, val bytes: Long, indices: List<Int>) {
        private val evidence = buildString {
            append("local-selection-v1:").append(key.topics?.encode() ?: key.hash)
            append(':').append(key.place.length).append(':').append(key.place)
            append(':').append(bytes)
            for (index in indices) append(':').append(index)
        }
        private val digest by lazy { io.github.gamesbyian.chunks.storage.sha256(evidence.toByteArray()) }
        fun fingerprint(id: UUID) = io.github.gamesbyian.chunks.storage.sha256("$id:$digest".toByteArray())
        override fun toString() = "Reviewed file selection"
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

    /** A separate disabled template. Keep every selection fingerprint bound to its original ID. */
    @Synchronized
    fun copyForAnySelection(context: Context, expected: List<Template>, original: Template): List<Template>? {
        if (original.selection == null || original !in expected || expected.size >= LIMIT ||
            expected.any { it.selection == null && it.rule == original.rule }) return null
        return replace(context, expected, expected + Template(UUID.randomUUID(), original.rule))
    }

    fun bound(rows: List<Template>, rule: Rule, selection: Selection) = rows.any {
        it.selection != null && it.rule == rule && it.accepts(selection)
    }

    @Synchronized
    fun saveSelection(context: Context, expected: List<Template>, draft: Rule, selection: Selection): List<Template>? {
        val rule = draft.copy(name = Rule.SUGGESTED_NAME)
        if (expected.size >= LIMIT || bound(expected, rule, selection)) return null
        val id = UUID.randomUUID()
        return replace(context, expected, expected + Template(id, rule, selection.fingerprint(id)))
    }

    @Synchronized
    fun edit(context: Context, expected: List<Template>, original: Template, draft: Rule): List<Template>? {
        val rule = draft.copy(name = Rule.SUGGESTED_NAME)
        if (original.rule.onError != draft.onError || original !in expected || expected.any { it.rule == rule }) return null
        return replace(context, expected, expected.map { if (it == original) it.copy(rule = rule) else it })
    }

    @Synchronized
    fun restrict(context: Context, expected: List<Template>, row: Template, selection: Selection?): List<Template>? {
        if (row !in expected || (row.selection == null) == (selection == null)) return null
        if (selection == null && expected.any { it.selection == null && it.rule == row.rule }) return null
        if (selection != null && bound(expected, row.rule, selection)) return null
        val changed = row.copy(selection = selection?.fingerprint(row.id))
        return replace(context, expected, expected.map { if (it == row) changed else it })
    }

    @Synchronized
    fun remove(context: Context, expected: List<Template>, row: Template): List<Template>? =
        if (row in expected) replace(context, expected, expected - row) else null

    data class ImportResult(val requested: Int, val added: Int)

    @Synchronized
    fun addPortable(context: Context, rules: List<Rule>): ImportResult? = guarded(context) {
        val file = file(context)
        val saved = readFile(file)
        val availableRules = saved.asSequence().filter { it.selection == null }.map { it.rule }.toSet()
        val wanted = rules.map { it.copy(name = Rule.SUGGESTED_NAME) }.distinct().filterNot { it in availableRules }
        val additions = wanted.take(LIMIT - saved.size).map { Template(UUID.randomUUID(), it) }
        val added = if (additions.isNotEmpty() &&
            guarded(context) { write(context, file, saved + additions) } != null) additions.size else 0
        ImportResult(wanted.size, added)
    }

    private fun replace(context: Context, expected: List<Template>, next: List<Template>) = guarded(context) {
        val file = file(context)
        if (readFile(file) == expected) write(context, file, next) else null
    }

    private fun write(context: Context, file: AtomicFile, next: List<Template>): List<Template>? {
        if (!LocalCompletionNotices.activityVisible(context)) return null
        var started = false
        try {
            file.writeDurableRecord { out ->
                started = true
                val timed = next.any { it.rule.hours != null }
                val ranged = timed || next.any { it.rule.maximumSelectedMiB != null }
                val sized = ranged || next.any { it.rule.minimumSelectedMiB != null }
                val scoped = sized || next.any { it.selection != null }
                val withEvent = scoped || next.any { it.rule.onError }
                out.writeInt(when {
                    timed -> HOURS_FORMAT
                    ranged -> RANGE_FORMAT
                    sized -> SIZE_FORMAT
                    next.distinctBy { it.rule }.size != next.size -> MULTIPLE_FORMAT
                    scoped -> SCOPED_FORMAT
                    withEvent -> EVENT_FORMAT
                    else -> FORMAT
                })
                out.writeByte(next.size)
                for ((id, rule, selection) in next) {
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
                    if (sized) out.writeInt(rule.minimumSelectedMiB ?: 0)
                    if (ranged) out.writeInt(rule.maximumSelectedMiB ?: 0)
                    if (timed) {
                        out.writeBoolean(rule.hours != null)
                        rule.hours?.let { out.write(it.toString().toByteArray(Charsets.US_ASCII)) }
                    }
                    if (scoped) {
                        out.writeBoolean(selection != null)
                        if (selection != null) out.write(selection.toByteArray(Charsets.US_ASCII))
                    }
                }
            }
        } finally {
            if (started) revision.value++
        }
        return readFile(file).takeIf { it == next }
    }

    private inline fun <T> guarded(context: Context, block: () -> T?): T? = try {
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
        return DataInputStream(stream.buffered()).use { input ->
            val version = input.readInt()
            val ranged = version == HOURS_FORMAT || version == RANGE_FORMAT
            val sized = version == SIZE_FORMAT || ranged
            require(version == FORMAT || version == EVENT_FORMAT || version == SCOPED_FORMAT || version == MULTIPLE_FORMAT || sized)
            val count = input.readUnsignedByte()
            require(count <= LIMIT)
            fun flag() = input.readUnsignedByte().also { require(it <= 1) } == 1
            val rows = List(count) {
                val id = UUID(input.readLong(), input.readLong())
                val match = when (input.readUnsignedByte()) {
                    0 -> Rule.Match.ALL
                    1 -> Rule.Match.ANY
                    2 -> Rule.Match.NONE
                    else -> throw IOException(tr("local_completion_templates.unknown_condition_group", "Unknown condition group"))
                }
                val rule = Rule(Rule.SUGGESTED_NAME, flag(), flag(), flag(), match,
                    input.readUnsignedByte().takeUnless { it == 0 }, flag(), onError = version != FORMAT && flag(),
                    minimumSelectedMiB = if (sized) input.readInt().takeUnless { it == 0 } else null,
                    maximumSelectedMiB = if (ranged) input.readInt().takeUnless { it == 0 } else null,
                    hours = if (version == HOURS_FORMAT && flag()) requireNotNull(CompletionHours.parse(
                        ByteArray(11).also { input.readFully(it) }.toString(Charsets.US_ASCII))) else null)
                val selection = if ((version == SCOPED_FORMAT || version == MULTIPLE_FORMAT || sized) && flag())
                    ByteArray(64).also { input.readFully(it) }.toString(Charsets.US_ASCII) else null
                Template(id, rule, selection)
            }
            require(input.read() == -1 && rows.distinctBy { it.id }.size == count &&
                (if (version == MULTIPLE_FORMAT || sized) rows.distinctBy { it.rule to it.selection }.size == count
                else rows.distinctBy { it.rule }.size == count))
            rows
        }
    }
}
