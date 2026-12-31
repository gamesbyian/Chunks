package io.github.gamesbyian.chunks.l10n

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.media.Json
import io.github.gamesbyian.chunks.storage.sha256
import java.io.File
import java.util.Locale

/**
 * The installed language packs and the one that is in use. Each pack is one app-private file, whose digest is kept with
 * its name, so a damaged file is never shown. A failed write leaves the earlier pack and the choice as they were.
 */
internal object LanguageStore {
    data class Installed(val key: String, val name: String, val tag: String?, val version: String, val catalog: String,
                         val messages: Int, val digest: String)

    var installed: List<Installed> by mutableStateOf(emptyList())
        private set
    /** Why the chosen language is not shown, until another choice is made. */
    var problem: String? by mutableStateOf(null)
        private set
    private var loadedFor: Context? = null

    private fun prefs(context: Context): SharedPreferences = context.getSharedPreferences("app-language", Context.MODE_PRIVATE)
    private fun folder(context: Context) = File(context.filesDir, "language-packs")
    private fun file(context: Context, key: String) = AtomicFile(File(folder(context), "$key.json"))

    /** Before the first text of the process, whether for a screen or for a notice from background work. */
    @Synchronized
    fun load(context: Context) {
        val app = context.applicationContext ?: context
        if (loadedFor === app) return
        loadedFor = app
        problem = null
        val saved = try { prefs(app) } catch (_: RuntimeException) { return }
        installed = try { saved.getStringSet(PACKS, null).orEmpty().mapNotNull(::entry).sortedBy { it.name.lowercase(Locale.ROOT) } }
            catch (_: ClassCastException) { emptyList() }
        val key = try { saved.getString(ACTIVE, null) } catch (_: ClassCastException) { null }
        ActiveLanguage.chosen = key?.let { chosen ->
            val row = installed.singleOrNull { it.key == chosen }
            (row?.let { read(app, it) }?.let(::ready)).also { if (it == null) problem = tr("l10n.store.damaged",
                "The chosen language pack is missing or damaged, so Chunks shows English. Import it again, or choose English") }
        }
    }

    fun document(context: Context, row: Installed): String? = bytes(context, row)?.toString(Charsets.UTF_8)

    /** [pack] added to the installed pack of the same language: its messages win, the others stay. Null when that one is damaged. */
    @Synchronized
    fun merged(context: Context, pack: LanguagePack): LanguagePack? {
        val row = installed.singleOrNull { it.key == pack.identity.key } ?: return pack
        val before = read(context.applicationContext ?: context, row) ?: return null
        return pack.copy(messages = before.messages + pack.messages)
    }

    /** The confirmed identity is in [pack]. Replacing the pack in use shows the new text at once. */
    @Synchronized
    fun install(context: Context, pack: LanguagePack): Boolean {
        val app = context.applicationContext ?: context
        val key = pack.identity.key?.takeIf(KEY::matches) ?: return false
        val name = pack.identity.name ?: return false
        if (installed.size >= MAX_PACKS && installed.none { it.key == key }) return false
        val content = pack.document().toByteArray(Charsets.UTF_8)
        if (content.size > LanguagePack.MAX_BYTES) return false
        val row = Installed(key, name, pack.identity.tag, pack.version, pack.catalog, pack.messages.size, sha256(content))
        val file = file(app, key); val prior = installed.singleOrNull { it.key == key }?.let { bytes(app, it) }
        return try {
            folder(app).mkdirs()
            write(file, content)
            val next = installed.filter { it.key != key } + row
            if (bytes(app, row) == null || !save(app, next, ActiveLanguage.chosen?.key)) {
                restore(file, prior); return false
            }
            installed = next.sortedBy { it.name.lowercase(Locale.ROOT) }
            if (ActiveLanguage.chosen?.key == key) ActiveLanguage.chosen = read(app, row)?.let(::ready)
            true
        } catch (_: java.io.IOException) { restore(file, prior); false
        } catch (_: RuntimeException) { restore(file, prior); false }
    }

    /** Null chooses built-in English, which always works. */
    @Synchronized
    fun choose(context: Context, row: Installed?): Boolean {
        val app = context.applicationContext ?: context
        val next = if (row == null) null else {
            if (row !in installed) return false
            read(app, row)?.let(::ready) ?: return false
        }
        val saved = save(app, installed, row?.key)
        if (saved || row == null) { ActiveLanguage.chosen = next; ActiveLanguage.showsEnglish = false; problem = null }
        return saved
    }

    /** Removing the language in use returns to English first. */
    @Synchronized
    fun remove(context: Context, row: Installed): Boolean {
        val app = context.applicationContext ?: context
        if (row !in installed) return false
        val next = installed - row
        val active = ActiveLanguage.chosen?.key.takeIf { it != row.key }
        val chosenButDamaged = try { prefs(app).getString(ACTIVE, null) == row.key } catch (_: ClassCastException) { true }
        if (!save(app, next, active)) return false
        if (active == null) ActiveLanguage.chosen = null
        if (chosenButDamaged) problem = null
        installed = next
        file(app, row.key).delete()
        return true
    }

    private fun save(context: Context, rows: List<Installed>, active: String?) = try {
        prefs(context).edit().putStringSet(PACKS, rows.mapTo(HashSet(), ::line)).putString(ACTIVE, active).commit()
    } catch (_: RuntimeException) { false }

    private fun line(row: Installed) = Json.obj("key" to Json.str(row.key), "name" to Json.str(row.name), "tag" to Json.str(row.tag),
        "version" to Json.str(row.version), "catalog" to Json.str(row.catalog), "messages" to Json.num(row.messages), "digest" to Json.str(row.digest)).encode()

    private fun entry(line: String): Installed? {
        val row = try { Json.parseUnique(line, 2_000, 20) } catch (_: io.github.gamesbyian.chunks.media.MediaJsonException) { return null }
        return Installed(row["key"]?.string?.takeIf(KEY::matches) ?: return null, row["name"]?.string ?: return null, row["tag"]?.string,
            row["version"]?.string ?: return null, row["catalog"]?.string ?: return null, row["messages"]?.int ?: return null, row["digest"]?.string ?: return null)
    }

    private fun write(file: AtomicFile, content: ByteArray) {
        val out = file.startWrite()
        try { out.write(content); file.finishWrite(out) } catch (error: java.io.IOException) { file.failWrite(out); throw error }
    }

    private fun restore(file: AtomicFile, prior: ByteArray?) {
        try { if (prior == null) file.delete() else write(file, prior) } catch (_: java.io.IOException) {}
    }

    private fun bytes(context: Context, row: Installed): ByteArray? = try {
        val file = file(context, row.key)
        if (file.baseFile.length() > LanguagePack.MAX_BYTES) null else file.readFully().takeIf { sha256(it) == row.digest }
    } catch (_: java.io.IOException) { null } catch (_: RuntimeException) { null }

    /** The digest shows that these are the bytes that import checked. */
    private fun read(context: Context, row: Installed): LanguagePack? {
        val content = bytes(context, row) ?: return null
        return try {
            val root = Json.parseUnique(content.toString(Charsets.UTF_8), LanguagePack.MAX_BYTES, 5 * LanguagePack.MAX_MESSAGES)
            val direction = root["language"]?.get("direction")?.string
            val messages = root["messages"]!!.obj.mapValues { it.value.string!! }
            LanguagePack(LanguagePack.Identity(row.name, row.tag, row.key.takeIf { row.tag == null }, direction?.let { it == "rtl" }),
                row.version, row.catalog, messages)
        } catch (_: RuntimeException) { null } catch (_: java.io.IOException) { null }
    }

    private fun ready(pack: LanguagePack): InstalledLanguage {
        val identity = pack.identity
        val numbers = identity.tag?.let { tag -> try { MessageNumbers.Of(Locale.forLanguageTag(tag)) } catch (_: RuntimeException) { null } }
        return InstalledLanguage(identity.key!!, identity.name!!, identity.tag, identity.runsRightToLeft(pack.messages),
            pack.messages, numbers ?: MessageNumbers.English)
    }

    internal fun forget() { loadedFor = null; ActiveLanguage.chosen = null; ActiveLanguage.showsEnglish = false; installed = emptyList(); problem = null }

    private val KEY = Regex("[a-z0-9](?:[a-z0-9-]{0,58}[a-z0-9])?")
    private const val PACKS = "packs"
    private const val ACTIVE = "active"
    const val MAX_PACKS = 24
}
