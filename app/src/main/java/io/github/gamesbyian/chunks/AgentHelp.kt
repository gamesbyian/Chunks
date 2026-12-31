package io.github.gamesbyian.chunks

import android.app.Activity
import android.content.Context
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.aya.android.Aya
import dev.aya.android.AyaBundledLaunchResult
import dev.aya.android.AyaCreativeTask
import dev.aya.android.AyaImageRequirements
import dev.aya.android.AyaInputOrigin
import dev.aya.android.AyaStructuredTask
import dev.aya.android.AyaTranslationKind
import dev.aya.android.AyaTranslationTask
import io.github.gamesbyian.chunks.l10n.LanguageTemplate
import io.github.gamesbyian.chunks.l10n.tr
import io.github.gamesbyian.chunks.media.ImageFormat
import io.github.gamesbyian.chunks.model.RemoteBackendKind

/**
 * Optional handoffs to a person's own assistant, through AYA. AYA shows the exact text, which the person can edit, copy, share
 * or cancel. Chunks puts no transfer, address, account or log in it, contacts no one and never hears back. The guide and
 * kits are made with this build (app/src/aya), and AYA refuses them for any other version.
 */
internal object AgentHelp {
    const val GUIDE = "aya/guide.md"
    const val SETTINGS_KIT = "aya/settings-kit.md"
    /** The schema_revision in the settings kit. */
    const val SETTINGS_SCHEMA = "chunks-settings-file-1"

    /** [question] is a suggestion by Chunks that names a kind of client at most. */
    fun ask(activity: Activity, screen: String, question: String? = null): AyaBundledLaunchResult =
        Aya.launchBundled(activity, GUIDE, screen, question)

    val settingsTask get() = AyaStructuredTask("Chunks settings file", ".json", "application/json", SETTINGS_SCHEMA,
        "Save the file on this device. In Chunks open ${tr("common.options", "Options")}, ${OptionsCategory.ABOUT.title}, " +
            "${tr("portable_settings_file.import_a_settings_file", "Import a settings file")}. Review each part and choose what to use. " +
            "For clients press ${tr("setup_completion.start", "Set these up in Connections")} and enter each sign-in there, in Chunks only.")

    fun configure(activity: Activity, screen: String, goal: String? = null): AyaBundledLaunchResult =
        Aya.launchStructuredBundled(activity, settingsTask, SETTINGS_KIT, GUIDE, screen, goal)

    /** One file with a part of the English text, small enough for an assistant to answer in one go. */
    data class Piece(val part: LanguageTemplate.Part, val number: Int, val of: Int) {
        val asset get() = "aya/translation-${part.file}-$number.md"
        val label get() = if (of == 1) part.label else tr("agent.piece", "{part}, {number} of {count}", part.label, number, of)
    }

    fun pieces(context: Context): List<Piece> {
        val files = context.assets.list("aya").orEmpty().toSet()
        return LanguageTemplate.Part.entries.flatMap { part ->
            val count = generateSequence(1) { it + 1 }.takeWhile { "translation-${part.file}-$it.md" in files }.count()
            (1..count).map { Piece(part, it, count) }
        }
    }

    fun translationTask(language: String) = AyaTranslationTask(AyaTranslationKind.LANGUAGE, language.trim(),
        "Save the file on this device. In Chunks open ${tr("common.options", "Options")}, ${OptionsCategory.APPEARANCE.title}, " +
            "${SettingsRegistry.language.label}, ${tr("language_options.import", "Import a language pack")}. " +
            "Chunks checks it and shows what it covers before anything is installed.")

    fun translate(activity: Activity, language: String, piece: Piece): AyaBundledLaunchResult =
        Aya.launchTranslationBundled(activity, translationTask(language), piece.asset, GUIDE, SettingsRegistry.language.label,
            questionOrigin = AyaInputOrigin.USER_ENTERED)

    /** Only the cover: a wide picture comes from a provider and cannot be imported. */
    val artworkTask get() = AyaCreativeTask("A cover for one download, as the person describes it", "poster or cover in the transfer list",
        AyaImageRequirements(2, 3, 720, 1080, ImageFormat.entries.map { it.mime }, transparentBackground = false, safeMarginPercent = 8),
        "Save the picture on this device. In Chunks open the same transfer again, then ${tr("ui.artwork_picker_dialog.choose_artwork", "Choose artwork")}, " +
            "${tr("ui.transfer_media_routes.from_device", "From device")}. Nothing changes before ${tr("ui.artwork_picker_dialog.use_this_image", "Use this image")}.",
        "At most 6 MB. Chunks shows it small in a list, so few details and little text work best. Chunks has not told you the name of the download. Ask what the picture should show.")

    fun artwork(activity: Activity): AyaBundledLaunchResult =
        Aya.launchCreativeBundled(activity, artworkTask, GUIDE, tr("ui.artwork_picker_dialog.choose_artwork", "Choose artwork"))

    /** Null once a review is open; otherwise why there is none. */
    fun problem(result: AyaBundledLaunchResult): String? = if (result is AyaBundledLaunchResult.Rejected)
        tr("agent.unavailable", "Could not prepare this for an assistant. Everything still works without one.") else null
}

/** A quiet second choice beside the ordinary way. It opens a text to review; nothing is sent by pressing it. */
@Composable
internal fun AgentButton(label: String, modifier: Modifier = Modifier, tag: String = "agent", enabled: Boolean = true,
                         launch: (Activity) -> AyaBundledLaunchResult) {
    val activity = LocalActivity.current
    var problem by remember { mutableStateOf<String?>(null) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton({ activity?.let { problem = AgentHelp.problem(launch(it)) } }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag),
            enabled = enabled && activity != null) { Text(label, textAlign = TextAlign.Center) }
        problem?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

@Composable
internal fun ConfigureWithAgent(screen: String, goal: String? = null, label: String = tr("agent.configure", "Configure with your agent")) =
    AgentButton(label, tag = "agent.configure") { AgentHelp.configure(it, screen, goal) }

@Composable
internal fun AskYourAgent(screen: String, question: String? = null, modifier: Modifier = Modifier) =
    AgentButton(tr("common.ask_your_agent", "Ask your agent"), modifier, tag = "agent.ask") { AgentHelp.ask(it, screen, question) }

/** Only the type of client goes along: never its name, address, sign-in or the message on the screen, which can hold an address. */
@Composable
internal fun AskAboutConnection(client: RemoteBackendKind, modifier: Modifier = Modifier) =
    AskYourAgent(tr("remote_screens.connect_client", "Connect client"),
        "Chunks cannot connect to my ${RemoteProtocolLabels.kind(client)} client, or I need help to sign in. Help me find out why. " +
            "Ask for the message on the screen, without my address, user name or password.", modifier)
