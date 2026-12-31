package io.github.gamesbyian.chunks

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.FilterChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.exports.SaveFile
import io.github.gamesbyian.chunks.exports.SaveFileNotice
import io.github.gamesbyian.chunks.l10n.ActiveLanguage
import io.github.gamesbyian.chunks.l10n.LanguageCatalog
import io.github.gamesbyian.chunks.l10n.LanguagePack
import io.github.gamesbyian.chunks.l10n.LanguageRecognition
import io.github.gamesbyian.chunks.l10n.LanguageStore
import io.github.gamesbyian.chunks.l10n.LanguageTemplate
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.privacy.activityOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal const val LANGUAGE_TAG = "language"

/** A checked file that waits for the person to confirm its language. A rotation replaces the screen, not this. */
internal object LanguageImport {
    class Review(val pack: LanguagePack, val recognized: LanguageRecognition.Result, val covered: Int, val total: Int)

    var review by mutableStateOf<Review?>(null)
    var refused by mutableStateOf<LanguagePack.Parsed.Refused?>(null)

    suspend fun check(context: Context, text: String) = withContext(Dispatchers.Default) {
        val catalog = catalog(context)
        when (val parsed = LanguagePack.parse(text, catalog)) {
            is LanguagePack.Parsed.Refused -> { review = null; refused = parsed }
            is LanguagePack.Parsed.Ok -> {
                val found = LanguageRecognition.identify(parsed.pack.messages, catalog)
                refused = null
                review = Review(parsed.pack, found, parsed.pack.coverage(catalog), catalog.entries.size)
            }
        }
    }

    /** Only the Language settings need the whole catalog, so nothing keeps it. */
    fun catalog(context: Context): LanguageCatalog =
        LanguageCatalog.parse(context.assets.open(LanguageCatalog.ASSET).use { it.readBytes().toString(Charsets.UTF_8) })

    /** Chosen by the person: a tag when there is one, otherwise a stable id for exactly this name. */
    fun confirmed(pack: LanguagePack, name: String, tag: String, rightToLeft: Boolean?): LanguagePack? {
        val shown = LanguagePack.validName(name) ?: return null
        val standard = if (tag.isBlank()) null else LanguagePack.validTag(tag) ?: return null
        val id = if (standard != null) null else pack.identity.id ?: LanguagePack.customId(shown)
        return pack.copy(identity = LanguagePack.Identity(shown, standard, id, rightToLeft))
    }
}

private val Target = Modifier.fillMaxWidth().heightIn(min = 48.dp)

/** Options > Appearance & accessibility > Language. Works without a network and without any other app. */
@Composable
internal fun LanguageOptions(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var managed by rememberSaveable { mutableStateOf<String?>(null) }
    var making by rememberSaveable { mutableStateOf(false) }
    var total by remember { mutableStateOf<Int?>(null) }
    var foreign by remember { mutableStateOf<PortableSettingsFile.Contents?>(null) }
    val installed = LanguageStore.installed
    val chosen = ActiveLanguage.chosen?.key

    fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true; notice = ""
        scope.launch {
            try { block() } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { notice = tr("language_options.failed", "That did not work, and the language did not change.") }
            finally { busy = false }
        }
    }
    fun shown() = languageShown(context)
    fun choose(row: LanguageStore.Installed?) = work {
        if (withContext(Dispatchers.IO) { LanguageStore.choose(context, row) }) shown()
        else notice = tr("language_options.not_chosen", "Could not use this language. Chunks kept the current one.")
    }
    val picker = rememberLauncherForActivityResult(remember { ActivityResultContracts.OpenDocument() }) { uri ->
        if (uri != null) work {
            when (val file = withContext(Dispatchers.Default) { ReturnedFile.read(context, uri) }) {
                is ReturnedFile.Language -> LanguageImport.check(context, file.text)
                is ReturnedFile.Settings -> foreign = file.contents
                is ReturnedFile.Problem -> notice = file.message
            }
        }
    }
    if (installed.isNotEmpty()) LaunchedEffect(Unit) {
        total = withContext(Dispatchers.Default) { try { LanguageImport.catalog(context).entries.size } catch (_: java.io.IOException) { null } }
    }

    Column(modifier.fillMaxWidth().testTag(LANGUAGE_TAG), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(SettingsRegistry.language.label, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        LanguageStore.problem?.let { SelectableMessage(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Column(Modifier.fillMaxWidth().selectableGroup()) {
            LanguageRow("en", tr("language_options.english", "English"), tr("language_options.built_in", "Built in"), chosen == null, !busy) { choose(null) }
            installed.forEach { row ->
                val covered = total?.let { tr("language_options.covers", "Version {version} · {messages} of {total} messages", row.version, row.messages, it) }
                    ?: tr("language_options.version", "Version {version}", row.version)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LanguageRow(row.key, row.name, covered, chosen == row.key, !busy, Modifier.weight(1f)) { choose(row) }
                    TextButton({ managed = if (managed == row.key) null else row.key; notice = "" }, enabled = !busy,
                        modifier = Modifier.testTag("$LANGUAGE_TAG.manage.${row.key}")) {
                        Text(if (managed == row.key) tr("language_options.close", "Close") else tr("language_options.manage", "Manage"))
                    }
                }
                if (managed == row.key) ManageLanguage(row, busy, ::work, { notice = it }) { wasShown -> managed = null; if (wasShown) shown() }
            }
        }
        if (ActiveLanguage.chosen != null) Row(Target.toggleable(ActiveLanguage.showsEnglish, role = Role.Switch) { ActiveLanguage.showsEnglish = it },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(tr("language_options.show_english", "Show the built-in English for now"), Modifier.weight(1f))
            ChunksSwitch("language.english", ActiveLanguage.showsEnglish, null)
        }
        OutlinedButton({ notice = ""; making = false; foreign = null
            try { picker.launch(arrayOf("application/json", "text/*", "application/octet-stream")) }
            catch (_: android.content.ActivityNotFoundException) { notice = tr("language_options.no_picker", "No app is available to choose a file.") }
        }, Target.testTag("$LANGUAGE_TAG.import"), enabled = !busy) {
            GlyphLabel(R.drawable.chunks_glyph_folder, tr("language_options.import", "Import a language pack"))
        }
        LanguageImportReview(busy, ::work) { notice = it }
        foreign?.let { ReturnedFileReview(it) { foreign = null } }
        OutlinedButton({ making = !making; notice = "" }, Target.testTag("$LANGUAGE_TAG.template"), enabled = !busy) {
            GlyphLabel(R.drawable.chunks_glyph_save, if (making) tr("language_options.close_template", "Close translation template")
                else tr("language_options.template", "Make a translation template"))
        }
        if (making) TemplateChoices(busy, ::work) { notice = it }
        TranslateWithAgent()
        if (notice.isNotEmpty()) SelectableMessage(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
    }
}

/** Every text on the screen is made again. This is the same path as a rotation, so open work continues. */
private fun languageShown(context: Context) { AppNoticeChannel.relabel(context); context.activityOrNull()?.recreate() }

/** The pack that was opened last, or why it cannot be used. Nothing is installed before a choice here. */
@Composable
internal fun LanguageImportReview(busy: Boolean, work: (suspend () -> Unit) -> Unit, say: (String) -> Unit) {
    val context = LocalContext.current
    LanguageImport.refused?.let { RefusedPack(it) }
    LanguageImport.review?.let { review ->
        ReviewPack(review, busy, { LanguageImport.review = null }) { given, use, add ->
            work {
                val pack = if (add) withContext(Dispatchers.IO) { LanguageStore.merged(context, given) } else given
                val stored = pack != null && withContext(Dispatchers.IO) { LanguageStore.install(context, pack) }
                if (!stored) say(tr("language_options.not_installed", "Could not keep this language pack. Nothing changed."))
                else {
                    LanguageImport.review = null
                    val row = LanguageStore.installed.single { it.key == given.identity.key }
                    val used = use && withContext(Dispatchers.IO) { LanguageStore.choose(context, row) }
                    if (used || ActiveLanguage.chosen?.key == row.key) languageShown(context)
                    else say(tr("language_options.installed", "{name} is installed.", row.name))
                }
            }
        }
    }
}

/** Ordinary templates stay above; this hands the same text to an assistant, one part at a time. */
@Composable
private fun TranslateWithAgent() {
    val context = LocalContext.current
    var open by rememberSaveable { mutableStateOf(false) }
    var language by rememberSaveable { mutableStateOf("") }
    var chosen by rememberSaveable { mutableStateOf(0) }
    var choosing by remember { mutableStateOf(false) }
    val pieces = remember { AgentHelp.pieces(context) }
    val piece = pieces.getOrNull(chosen) ?: return
    TextButton({ open = !open }, Target.testTag("$LANGUAGE_TAG.agent")) {
        Text(if (open) tr("agent.translate_close", "Close making a pack with your AI") else tr("agent.translate", "Make a language pack with your AI")) }
    if (!open) return
    Text(tr("agent.translate_help", "Your own assistant can write a language pack. Each file it returns covers one part; import them one after another. " +
        "The first parts are the screens you see most."), style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(language, { language = it.replace('\n', ' ').take(160) }, Modifier.fillMaxWidth().testTag("$LANGUAGE_TAG.agent.language"),
        label = { Text(tr("agent.language", "Language, and a style if you like")) }, singleLine = true)
    Column {
        OutlinedButton({ choosing = true }, Target) { Text(piece.label) }
        DropdownMenu(choosing, { choosing = false }) {
            pieces.forEachIndexed { index, one -> DropdownMenuItem({ Text(one.label) }, { chosen = index; choosing = false }) }
        }
    }
    AgentButton(tr("agent.review", "Review the request"), tag = "$LANGUAGE_TAG.agent.review", enabled = language.isNotBlank()) {
        AgentHelp.translate(it, language, piece) }
}

@Composable
private fun LanguageRow(key: String, name: String, detail: String, selected: Boolean, enabled: Boolean, modifier: Modifier = Modifier, onChoose: () -> Unit) =
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$LANGUAGE_TAG.$key")
        .selectable(selected, enabled = enabled, role = Role.RadioButton) { if (!selected) onChoose() },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        RadioButton("language.$key", selected, null)
        Column { Text(name); Text(detail, style = MaterialTheme.typography.bodySmall) }
    }

@Composable
private fun ManageLanguage(row: LanguageStore.Installed, busy: Boolean, work: (suspend () -> Unit) -> Unit, say: (String) -> Unit, removed: (Boolean) -> Unit) {
    val context = LocalContext.current
    val file = "chunks-language-${row.key}.json"
    suspend fun bytes() = withContext(Dispatchers.IO) { LanguageStore.document(context, row)?.toByteArray(Charsets.UTF_8) }
    val damaged = tr("language_options.damaged", "This language pack is damaged. Import it again.")
    ResponsiveActionGroup(maxColumns = 3) { place ->
        OutlinedButton({ work { bytes()?.let { SaveFile.start(context, file, "application/json", it) } ?: say(damaged) } }, place, enabled = !busy) {
            Text(tr("common.save_file", "Save file")) }
        OutlinedButton({ work { bytes()?.let { OwnedDiagnosticShare.shareReviewed(context, file, it, "application/json",
            tr("language_options.pack_label", "language pack")) { true } } ?: say(damaged) } }, place, enabled = !busy) {
            Text(tr("language_options.share", "Share")) }
        OutlinedButton({ work {
            val shown = ActiveLanguage.chosen?.key == row.key
            if (withContext(Dispatchers.IO) { LanguageStore.remove(context, row) }) removed(shown)
            else say(tr("language_options.not_removed", "Could not remove this language pack. Nothing changed."))
        } }, place.testTag("$LANGUAGE_TAG.remove.${row.key}"), enabled = !busy) { Text(tr("language_options.remove", "Remove")) }
    }
    SaveFileNotice(file)
}

@Composable
private fun RefusedPack(refused: LanguagePack.Parsed.Refused) {
    SelectableMessage((listOf(refused.reason + ".") + refused.problems).joinToString("\n"),
        Modifier.testTag("$LANGUAGE_TAG.refused").semantics { liveRegion = LiveRegionMode.Polite },
        MaterialTheme.colorScheme.error, MaterialTheme.typography.bodySmall)
}

@Composable
private fun ReviewPack(review: LanguageImport.Review, busy: Boolean, cancel: () -> Unit, install: (LanguagePack, Boolean, Boolean) -> Unit) {
    val pack = review.pack
    val likely = (review.recognized as? LanguageRecognition.Result.Likely)?.language
    var name by rememberSaveable(review) { mutableStateOf(pack.identity.name ?: likely?.takeIf { sameLanguage(pack.identity.tag, it.tag) != false }?.name.orEmpty()) }
    var tag by rememberSaveable(review) { mutableStateOf(pack.identity.tag ?: likely?.tag?.takeIf { pack.identity.id == null && pack.identity.name == null }.orEmpty()) }
    var rightToLeft by rememberSaveable(review) { mutableStateOf(pack.identity.runsRightToLeft(pack.messages)) }
    val confirmed = LanguageImport.confirmed(pack, name, tag, rightToLeft)
    val replaces = confirmed?.let { next -> LanguageStore.installed.singleOrNull { it.key == next.identity.key } }
    SettingsCard(Modifier.testTag("$LANGUAGE_TAG.review"), raised = true) {
        Text(tr("language_options.review", "Review language pack"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        Text(tr("language_options.review_covers", "{covered} of {total} messages. The rest stay in English.", review.covered, review.total) +
            if (pack.unknown == 0) "" else " " + tr("language_options.review_unknown", "{count, plural, one {# message belongs} other {# messages belong}} to another version of Chunks.", pack.unknown),
            style = MaterialTheme.typography.bodySmall)
        Text(tr("language_options.trust", "Language packs come from other people, and Chunks cannot check that they are right. Use one that you trust. Reviews that delete or send something can always be read in English."),
            style = MaterialTheme.typography.bodySmall)
        when {
            likely == null -> {
                Text(tr("language_options.unsure", "Chunks cannot tell which language this is. Check its name."), style = MaterialTheme.typography.bodySmall)
                val candidates = (review.recognized as LanguageRecognition.Result.Uncertain).candidates
                if (candidates.isNotEmpty() && pack.identity.name == null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    candidates.forEach { TextButton({ name = it.name; tag = it.tag }) { Text(it.name) } }
                }
            }
            tag.isNotBlank() && sameLanguage(tag, likely.tag) == true -> Text(tr("language_options.looks_like", "Its words look like {name}.", likely.name),
                style = MaterialTheme.typography.bodySmall)
            else -> {
                Text(tr("language_options.conflict", "Its words look like {name}. Check that the name below is right.", likely.name),
                    Modifier.testTag("$LANGUAGE_TAG.conflict"))
                TextButton({ name = likely.name; tag = likely.tag; rightToLeft = LanguagePack.Identity(null, likely.tag, null, null).runsRightToLeft(pack.messages) }) {
                    Text(tr("language_options.use_suggestion", "Use {name}", likely.name)) }
            }
        }
        OutlinedTextField(name, { name = it.take(2 * LanguagePack.MAX_NAME) }, Modifier.fillMaxWidth().testTag("$LANGUAGE_TAG.name"),
            label = { Text(tr("language_options.name", "Language name")) }, singleLine = true, isError = LanguagePack.validName(name) == null)
        OutlinedTextField(tag, { tag = it.take(60) }, Modifier.fillMaxWidth().testTag("$LANGUAGE_TAG.tag"),
            label = { Text(tr("language_options.tag", "Language tag (optional)")) }, singleLine = true,
            supportingText = { Text(tr("language_options.tag_help", "Such as pt-BR. Leave it empty for a language without one.")) },
            isError = tag.isNotBlank() && LanguagePack.validTag(tag) == null)
        FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!rightToLeft, { rightToLeft = false }, { Text(tr("language_options.left_to_right", "Left to right")) }, Modifier.heightIn(min = 48.dp))
            FilterChip(rightToLeft, { rightToLeft = true }, { Text(tr("language_options.right_to_left", "Right to left")) }, Modifier.heightIn(min = 48.dp))
        }
        // A language is often made in several files, so a new one adds to what is there.
        var add by rememberSaveable(review) { mutableStateOf(true) }
        replaces?.let {
            Text(if (add) tr("language_options.adds", "Adds its {count, plural, one {# message} other {# messages}} to {name}, which has {before}. Where both translate a message, this file is used.",
                    pack.messages.size, it.name, it.messages)
                else tr("language_options.replaces", "Replaces {name}, version {old}, with version {new}.", it.name, it.version, pack.version),
                style = MaterialTheme.typography.bodySmall)
            Row(Target.toggleable(!add, enabled = !busy, role = Role.Checkbox) { on -> add = !on }.testTag("$LANGUAGE_TAG.replace"), verticalAlignment = Alignment.CenterVertically) {
                Checkbox("language.replace", !add, null)
                Text(tr("language_options.replace_all", "Remove its other translations first"))
            }
        }
        ResponsiveActionGroup(maxColumns = 3) { place ->
            Button({ confirmed?.let { install(it, true, add) } }, place.testTag("$LANGUAGE_TAG.use"), enabled = !busy && confirmed != null) {
                Text(tr("language_options.install_and_use", "Install and use")) }
            OutlinedButton({ confirmed?.let { install(it, false, add) } }, place, enabled = !busy && confirmed != null) {
                Text(tr("language_options.install", "Install")) }
            OutlinedButton(cancel, place, enabled = !busy) { Text(tr("common.cancel", "Cancel")) }
        }
    }
}

/** Null when nothing is claimed. A regional or script form is the same language; Chinese scripts are told apart. */
internal fun sameLanguage(claimed: String?, recognized: String): Boolean? {
    if (claimed.isNullOrBlank()) return null
    val one = LanguagePack.validTag(claimed)?.let(java.util.Locale::forLanguageTag) ?: return false
    val other = java.util.Locale.forLanguageTag(recognized)
    fun code(locale: java.util.Locale) = when (locale.language) { "no", "nn" -> "nb"; "iw" -> "he"; "in" -> "id"; "tl" -> "fil"; else -> locale.language }
    fun script(locale: java.util.Locale) = locale.script.ifEmpty { if (locale.country in setOf("TW", "HK", "MO")) "Hant" else "Hans" }
    return when {
        code(one) != code(other) -> false
        one.getExtension('x') != other.getExtension('x') -> false
        code(one) == "zh" -> script(one) == script(other)
        else -> true
    }
}

@Composable
private fun TemplateChoices(busy: Boolean, work: (suspend () -> Unit) -> Unit, say: (String) -> Unit) {
    val context = LocalContext.current
    var parts by remember { mutableStateOf(setOf(LanguageTemplate.Part.EVERYDAY)) }
    Text(tr("language_options.template_help", "One file with the English text and instructions for a translator or an AI. It holds nothing about you or your transfers. " +
            "Fill in any part, then import it here."),
        style = MaterialTheme.typography.bodySmall)
    LanguageTemplate.Part.entries.forEach { part ->
        Row(Target.toggleable(part in parts, enabled = !busy, role = Role.Checkbox) { parts = if (it) parts + part else parts - part },
            verticalAlignment = Alignment.CenterVertically) {
            Checkbox("language.${part.file}", part in parts, null)
            Text(part.label)
        }
    }
    val file = "chunks-translation-${if (parts.size == LanguageTemplate.Part.entries.size) "all" else parts.sorted().joinToString("-") { it.file }}.json"
    suspend fun bytes() = withContext(Dispatchers.Default) { LanguageTemplate.document(LanguageImport.catalog(context), parts).toByteArray(Charsets.UTF_8) }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton({ work { SaveFile.start(context, file, "application/json", bytes()) } }, place, enabled = !busy && parts.isNotEmpty()) {
            Text(tr("common.save_file", "Save file")) }
        OutlinedButton({ work {
            OwnedDiagnosticShare.shareReviewed(context, file, bytes(), "application/json", tr("language_options.template_label", "translation template")) { true }
            say(tr("common.opened_sharing_saving_depends_on_the_receiving", "Opened sharing. Saving depends on the receiving app."))
        } }, place, enabled = !busy && parts.isNotEmpty()) { Text(tr("language_options.share", "Share")) }
    }
    SaveFileNotice(file)
}
