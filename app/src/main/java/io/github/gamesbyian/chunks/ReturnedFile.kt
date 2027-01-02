package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.aya.android.AyaImportDecision
import dev.aya.android.AyaImportFile
import dev.aya.android.AyaImportPicker
import dev.aya.android.AyaImportRegistry
import dev.aya.android.AyaImportRoute
import dev.aya.android.AyaImportValidation
import io.github.gamesbyian.chunks.l10n.LanguagePack
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.media.ImageFormat
import io.github.gamesbyian.chunks.rpc.readAtMost

/**
 * A file that a person chose to import, recognized by its content and never by its name or by where it was opened. It only
 * says which importer the file belongs to. That importer still checks it, shows it and changes nothing by itself.
 */
internal sealed interface ReturnedFile {
    data class Settings(val contents: PortableSettingsFile.Contents) : ReturnedFile {
        /** Only clients to sign in to, which Connections handles by itself. */
        val setup get() = contents.setup?.takeIf { contents == PortableSettingsFile.only(setup = it) }
        override fun toString() = "ReturnedFile.Settings(private)"
    }
    class Language(val text: String) : ReturnedFile
    data class Problem(val message: String) : ReturnedFile

    companion object {
        private const val MAX_BYTES = AyaImportPicker.HARD_MAX_BYTES

        suspend fun read(context: Context, uri: Uri): ReturnedFile {
            val bytes = ProviderDocumentRead.read<ByteArray?>(context.contentResolver, uri, { null }, { null }) { input, read ->
                input.readAtMost(MAX_BYTES + 1, read.checkActive)
            } ?: return Problem(tr("returned_file.unreadable", "This file could not be read. Nothing was changed."))
            return open(bytes, context.packageName)
        }

        private fun utf8(bytes: ByteArray): String? = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) { null }

        fun open(text: String, installedApp: String) = open(text.toByteArray(Charsets.UTF_8), installedApp)

        fun open(bytes: ByteArray, installedApp: String): ReturnedFile {
            if (bytes.size > MAX_BYTES) return Problem(tr("returned_file.too_large", "This file is too large to import. Nothing was changed."))
            if (ImageFormat.sniff(bytes) != null) return Problem(tr("returned_file.image",
                "This is a picture. Open the transfer it is for, use Choose artwork, then From device. Nothing was changed."))
            val text = utf8(bytes)?.removePrefix("\uFEFF")
            val format = text?.let(ReturnedFileFormat::of)
            // The registry only chooses a route by the name found above; the file itself is read once, by its own importer.
            val file = AyaImportFile.fromBytes(format.orEmpty().toByteArray())
            var opened: ReturnedFile? = null
            fun route(name: String, vararg formats: String, read: (String) -> ReturnedFile?) = object : AyaImportRoute {
                override val id = formats.first()
                override val title = name
                override fun recognizes(file: AyaImportFile) = format in formats
                override fun validate(file: AyaImportFile): AyaImportValidation {
                    opened = text?.let(read)
                    return if (opened != null) AyaImportValidation.Valid(name)
                        else AyaImportValidation.Invalid(tr("returned_file.damaged", "This is a {kind}, but Chunks cannot use it as it is. Nothing was changed.", name))
                }
            }
            val decision = AyaImportRegistry(installedApp, listOf(
                route(tr("returned_file.settings", "Chunks settings file"), PortableSettingsFile.FORMAT) { PortableSettingsFile.parse(it)?.let(::Settings) },
                route(tr("returned_file.setup", "list of remote clients"), PortableSetup.FORMAT) { source ->
                    (PortableSetup.parse(source) as? PortableSetup.Parsed.Ok)?.let { Settings(PortableSettingsFile.only(setup = it)) } },
                route(tr("returned_file.seeding", "set of seeding rules"), PortableSeedingRules.FORMAT, PortableSeedingTemplate.FORMAT) { source ->
                    (PortableSeedingRules.decode(source) ?: PortableSeedingTemplate.decode(source)?.let { listOf(PortableSeedingRules.Entry(null, it)) })
                        ?.let { Settings(PortableSettingsFile.only(seeding = it)) } },
                route(tr("returned_file.template", "download template"), PortableCompletionTemplate.FORMAT, PortableCompletionTemplate.ERROR_FORMAT) { source ->
                    PortableCompletionTemplate.decode(source)?.let { Settings(PortableSettingsFile.only(templates = listOf(it))) } },
                // The language importer names each message it cannot use, so it does its own check.
                route(tr("returned_file.language", "language pack"), LanguagePack.FORMAT) { Language(it) }
            )).inspect(file)
            return when (decision) {
                is AyaImportDecision.Ready -> requireNotNull(opened)
                is AyaImportDecision.Unusable -> Problem(decision.explanation)
                else -> Problem(tr("returned_file.unknown", "Chunks does not know this kind of file. Nothing was changed."))
            }
        }
    }
}

/** What belongs to another importer than the one it was opened from: the same review, right here. */
@Composable
internal fun ReturnedFileReview(contents: PortableSettingsFile.Contents, onComplete: (() -> Unit)? = null, close: () -> Unit) =
    Column(Modifier.fillMaxWidth().testTag("returned.file"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PortableSettingsParts(contents, onComplete)
        OutlinedButton(close, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(tr("portable_settings_file.close_settings_file", "Close settings file")) }
    }
