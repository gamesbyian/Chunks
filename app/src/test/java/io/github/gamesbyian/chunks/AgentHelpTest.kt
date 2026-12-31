package io.github.gamesbyian.chunks

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import dev.aya.android.AyaBundledLaunchResult
import dev.aya.android.AyaReferenceCheck
import dev.aya.android.AyaReferenceVerifier
import dev.aya.android.AyaStructuredKitCheck
import dev.aya.android.AyaStructuredKitVerifier
import dev.aya.android.AyaTranslationKitCheck
import dev.aya.android.AyaTranslationKitVerifier
import io.github.gamesbyian.chunks.l10n.LanguagePack
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.seeding.RateLimit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** What Chunks hands to an assistant is checked against the app itself, and what comes back can only open a review. */
@RunWith(RobolectricTestRunner::class)
class AgentHelpTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName!!
    private fun asset(name: String) = context.assets.open(name).use { it.readBytes().decodeToString() }

    /** The lists in the kit are written down once, from the code. After a change, copy the files that this test names. */
    @Test fun theKitDescribesExactlyTheSettingsOfThisVersion() {
        val lists = mapOf(
            "preferences" to DevicePreferences.all.joinToString("\n") { "- `${it.id}` (${it.label}): ${it.form}. Default ${if (it.default.isEmpty()) "empty" else "`${it.default}`"}." },
            "rate_units" to RateLimit.Unit.entries.joinToString(", ") { "`${it.name}`" },
            "routing_kinds" to SmartRoutingPreview.Kind.entries.joinToString(", ") { "`${it.name}`" },
            "web_traffic" to WebTraffic.entries.joinToString(", ") { "`${it.name}` (${it.label})" })
        val stale = lists.filter { (name, text) -> File("src/aya/generated/$name.md").takeIf { it.isFile }?.readText()?.trimEnd() != text }
        stale.forEach { (name, text) -> File("build/aya-generated/$name.md").apply { parentFile!!.mkdirs() }.writeText(text + "\n") }
        assertEquals("copy app/build/aya-generated/* to app/src/aya/generated/", emptySet<String>(), stale.keys)
        DevicePreferences.all.forEach { assertTrue(it.id, it.accepts(it.default)) }
    }

    @Test fun theGuideAndEveryKitAreForTheInstalledVersion() {
        val guide = asset(AgentHelp.GUIDE)
        assertTrue(AyaReferenceVerifier.verify(guide, context.packageName, version).toString(),
            AyaReferenceVerifier.verify(guide, context.packageName, version) is AyaReferenceCheck.Accepted)
        assertTrue(AyaReferenceVerifier.verify(guide, context.packageName, "$version.1") is AyaReferenceCheck.Rejected)
        val kit = asset(AgentHelp.SETTINGS_KIT)
        val checked = AyaStructuredKitVerifier.verify(kit, context.packageName, version, AgentHelp.settingsTask)
        assertTrue(checked.toString(), checked is AyaStructuredKitCheck.Accepted)
        val names = mutableSetOf<String>()
        val pieces = AgentHelp.pieces(context)
        for (piece in pieces) {
            val text = asset(piece.asset)
            assertTrue(piece.asset, AyaTranslationKitVerifier.verify(text, context.packageName, version) is AyaTranslationKitCheck.Accepted)
            assertTrue("${piece.asset} ${text.length}", text.length + guide.length < 200_000)
            val rows = JSONObject(text.substringAfter("## Source catalog").substringAfter("```json\n").substringBefore("\n```"))
            rows.keys().forEach { assertTrue(it, names.add(it)) }
        }
        val catalog = JSONObject(asset("language/catalog.json"))
        assertEquals(catalog.getJSONObject("messages").keys().asSequence().toSet(), names)
        assertTrue(asset(pieces[0].asset).contains("\"catalog\": \"${catalog.getString("catalog")}\""))
        for (text in listOf(guide, kit, asset(pieces[0].asset))) assertFalse(text.contains("{{"))
    }

    /** The examples in the kit are the ones a person would import. */
    @Test fun theExamplesImportAsTheKitSays() {
        val kit = asset(AgentHelp.SETTINGS_KIT)
        for (name in listOf("minimal", "household")) {
            val text = File("src/aya/$name.json").readText().trimEnd()
            assertTrue(name, kit.contains(text))
            val file = (ReturnedFile.open(text, context.packageName) as ReturnedFile.Settings).contents
            assertEquals(name, 0, file.unknownParts)
            assertEquals(name, 0, file.setup!!.skipped)
            if (name == "household") {
                assertEquals(3, file.preferences!!.values.size)
                assertEquals(listOf(3, 2, 1, 2, 1), listOf(file.setup!!.entries.size, file.guidance.size, file.seeding.size, file.routes.size, file.templates.size))
            }
        }
    }

    @Test fun aReturnedFileIsKnownByItsContentAndNeverByAGuess() {
        fun open(text: String) = ReturnedFile.open(text, context.packageName)
        val setup = """{"format":"chunks-setup","version":1,"profiles":[{"client":"aria2","label":"Desk","address":"https://desk.example/jsonrpc"}]}"""
        assertEquals("Desk", (open(setup) as ReturnedFile.Settings).setup!!.entries.single().label)
        assertTrue(open("\uFEFF$setup") is ReturnedFile.Settings)
        assertNull((open(File("src/aya/household.json").readText()) as ReturnedFile.Settings).setup)
        assertTrue(open("""{"format":"${LanguagePack.FORMAT}"}""") is ReturnedFile.Language)
        val rules = """{"format":"chunks-seeding-rules-v1","rules":[]}"""
        for (bad in listOf(setup.dropLast(4), setup.replace("chunks-setup", "other-setup"), "[$setup]", "", "Here is your file:\n$setup", rules,
            "\u0089PNG\r\n\u001a\n")) assertTrue(bad, open(bad) is ReturnedFile.Problem)
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(32)
        assertTrue((ReturnedFile.open(png, context.packageName) as ReturnedFile.Problem).message.contains("picture"))
    }

    @Test fun everyRequestOpensAReviewAndSendsNothing() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val piece = AgentHelp.pieces(context)
        val requests = listOf<() -> AyaBundledLaunchResult>({ AgentHelp.ask(activity, "Connect client", "Why?") }, { AgentHelp.configure(activity, "Connections") },
            { AgentHelp.artwork(activity) }, { AgentHelp.translate(activity, " Français, plain and friendly ", piece.first()) },
            { AgentHelp.translate(activity, "x".repeat(160), piece.maxBy { asset(it.asset).length }) })
        requests.forEachIndexed { index, request ->
            ShadowDialog.reset()
            assertNull("$index", AgentHelp.problem(request()))
            assertTrue("$index", ShadowDialog.getLatestDialog()!!.isShowing)
            assertNull("$index", shadowOf(activity).nextStartedActivity as Intent?)
        }
        assertTrue(AgentHelp.artworkTask.toString().contains("image/webp"))
        for (kind in RemoteBackendKind.entries) assertTrue(RemoteProtocolLabels.kind(kind).isNotBlank())
    }

    private fun texts(view: View): List<String> = when (view) {
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        is TextView -> listOf(view.text.toString())
        else -> emptyList()
    }

    /** The person can read all that goes along, and it names Chunks as its author and never asks for a sign-in. */
    @Test fun theSettingsRequestSaysWhoWroteItAndKeepsSignInsInChunks() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        assertNull(AgentHelp.problem(AgentHelp.configure(activity, "Connections", "Set up one or more remote torrent clients in Chunks.")))
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val shown = texts(ShadowDialog.getLatestDialog()!!.window!!.decorView).joinToString("\n")
        for (part in listOf("Message from: Chunks", "The person may not have written or read this material", "Set these up in Connections",
            "never collect, use or include credential values", "accessible labelled text fields", "Import a settings file", version))
            assertTrue("$part\n$shown".take(3_000), part in shown)
        val kit = asset(AgentHelp.SETTINGS_KIT)
        for (part in listOf("rpcSecret", "signInHelp", "Complete your setup")) assertTrue(part, part in kit)
    }
}
