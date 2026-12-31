package io.github.gamesbyian.chunks.l10n

import android.content.Context
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import io.github.gamesbyian.chunks.AgentHelp
import io.github.gamesbyian.chunks.ConnectionTool
import io.github.gamesbyian.chunks.DevicePreferences
import io.github.gamesbyian.chunks.LanguageImport
import io.github.gamesbyian.chunks.LanguageOptions
import io.github.gamesbyian.chunks.OptionsCategory
import io.github.gamesbyian.chunks.PortableSettingsFile
import io.github.gamesbyian.chunks.SettingsRegistry
import io.github.gamesbyian.chunks.remoteLabel
import io.github.gamesbyian.chunks.withoutRemotePrefix
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h5000dp")
class LanguageStoreTest {
    @get:Rule val rule = createComposeRule()
    private val context: Context = RuntimeEnvironment.getApplication()
    private val catalog by lazy { LanguageImport.catalog(context) }

    @Before @After fun english() {
        LanguageStore.installed.toList().forEach { LanguageStore.remove(context, it) }
        LanguageStore.choose(context, null); LanguageImport.review = null; LanguageImport.refused = null
    }

    private fun pack(name: String, tag: String?, vararg messages: Pair<String, String>, version: String = "1") =
        LanguagePack(LanguagePack.Identity(name, tag, if (tag == null) LanguagePack.customId(name) else null, null), version, "en-old", mapOf(*messages))
    private fun use(pack: LanguagePack): LanguageStore.Installed {
        assertTrue(LanguageStore.install(context, pack))
        return LanguageStore.installed.single { it.key == pack.identity.key }.also { assertTrue(LanguageStore.choose(context, it)) }
    }
    private fun restart() { LanguageStore.forget(); LanguageStore.load(context) }
    private val cancel get() = tr("common.cancel", "Cancel")
    private val add get() = tr("common.add", "Add")

    @Test fun aLanguageLastsThroughRestartUpdatesAndRemoval() {
        val german = use(pack("Deutsch", "de", "common.cancel" to "Abbrechen"))
        assertEquals("Abbrechen", cancel); assertEquals("a message without a translation is English", "Add", add)
        restart()
        assertEquals("Abbrechen", cancel); assertNull(LanguageStore.problem)

        val more = pack("Deutsch", "de", "common.add" to "Neu", version = "2")
        assertTrue(LanguageStore.install(context, LanguageStore.merged(context, more)!!))
        assertEquals(listOf("Abbrechen", "Neu"), listOf(cancel, add))
        assertEquals(listOf("2"), LanguageStore.installed.map { it.version })
        assertTrue(LanguageStore.install(context, more)); assertEquals(listOf("Cancel", "Neu"), listOf(cancel, add))

        val invented = use(pack("Grymmish", null, "common.cancel" to "Narp"))
        assertEquals("Narp", cancel); assertEquals(2, LanguageStore.installed.size)
        assertFalse("the old entry is no longer there", LanguageStore.choose(context, german)); assertEquals("Narp", cancel)
        assertTrue(LanguageStore.remove(context, invented)); assertEquals("Cancel", cancel)
        restart(); assertEquals("Cancel", cancel); assertEquals(listOf("Deutsch"), LanguageStore.installed.map { it.name })
        assertEquals("only the installed pack has a file", 1, File(context.filesDir, "language-packs").list()!!.size)
    }

    @Test fun aDamagedPackShowsEnglishSaysSoAndCanBeReplaced() {
        val pack = pack("Deutsch", "de", "common.cancel" to "Abbrechen")
        use(pack)
        File(context.filesDir, "language-packs/de.json").appendText(" ")
        restart()
        assertEquals("Cancel", cancel); assertNotNull(LanguageStore.problem)
        assertFalse(LanguageStore.choose(context, LanguageStore.installed.single()))
        assertNull("nothing can be added to it", LanguageStore.merged(context, pack))
        use(pack); assertEquals("Abbrechen", cancel); assertNull(LanguageStore.problem)
        File(context.filesDir, "language-packs/de.json").delete()
        restart(); assertEquals("Cancel", cancel)
        assertTrue(LanguageStore.choose(context, null)); assertNull(LanguageStore.problem)
    }

    @Test fun anImportThatCannotBeKeptLeavesTheLanguageInUse() {
        use(pack("Deutsch", "de", "common.cancel" to "Abbrechen"))
        assertFalse(LanguageStore.install(context, LanguagePack(LanguagePack.Identity(null, "fr", null, null), "1", "x", mapOf("common.cancel" to "Annuler"))))
        val blocked = File(context.filesDir, "language-packs/fr.json").apply { mkdirs(); File(this, "x").writeText("x") }
        assertFalse(LanguageStore.install(context, pack("Français", "fr", "common.cancel" to "Annuler")))
        assertEquals("Abbrechen", cancel); assertEquals(listOf("de"), LanguageStore.installed.map { it.key })
        blocked.deleteRecursively()
        restart(); assertEquals("Abbrechen", cancel)
    }

    /** Values that are made once, before a language is chosen, must not keep its old text. */
    @Test fun everyRegisteredNameFollowsTheLanguage() {
        fun names() = SettingsRegistry.pages.flatMap { SettingsRegistry.pageSettings(it) }.map { it.id to it.label } +
            SettingsRegistry.clientSettings.map { it.descriptor.id to SettingsRegistry.definition(it.descriptor.id)!!.label } +
            DevicePreferences.all.map { it.id to it.label } + OptionsCategory.entries.map { it.name to it.title } +
            ConnectionTool.entries.map { it.name to it.title } + LanguageTemplate.Part.entries.map { it.name to it.label }
        val before = names()
        use(pseudo(rightToLeft = false))
        val after = names()
        assertEquals("only a protocol's own name stays", emptyList<String>(), before.zip(after).filter { (old, new) -> '⟦' !in new.second && old.second != "DHT" }.map { (old, _) -> "${old.first} ${old.second}" })
        assertEquals(before.map { it.first }, after.map { it.first })
        val export = DevicePreferences.all.map { it.id to it.default }
        LanguageStore.choose(context, null)
        assertEquals("stored forms have no language", export, DevicePreferences.all.map { it.id to it.default })
        assertEquals(before, names())
    }

    /** Every message, longer than English and with visible ends. */
    private fun pseudo(rightToLeft: Boolean) = LanguagePack(LanguagePack.Identity("Pseudo", null, "x-pseudo", rightToLeft), "1", catalog.version,
        catalog.entries.mapValues { (_, entry) -> "⟦" + entry.english + "~".repeat(entry.english.length / 3) + "⟧" })

    @Test fun aPersonReviewsAPackThenUsesItAndGoesBackToEnglish() {
        // Without its activity, so that the page stays while the language changes.
        rule.setContent { CompositionLocalProvider(LocalActivityResultRegistryOwner provides LocalActivityResultRegistryOwner.current!!, LocalContext provides context) { Column(Modifier.verticalScroll(rememberScrollState())) { LanguageOptions() } } }
        val text = """{"format":"chunks-language-pack","schema":1,"catalog":"${catalog.version}","packVersion":"3","language":{"name":"","tag":""},
            "messages":{"common.cancel":"Abbrechen","language_options.import":"Sprachpaket importieren"}}"""
        runBlocking { LanguageImport.check(context, text) }
        rule.waitForIdle()
        assertEquals("a review installs nothing", 0, LanguageStore.installed.size)
        rule.onNodeWithTag("language.name").performScrollTo().performTextReplacement(" ")
        rule.onNodeWithTag("language.use").assertIsNotEnabled()
        rule.onNodeWithTag("language.name").performTextReplacement("Deutsch"); rule.onNodeWithTag("language.tag").performTextReplacement("de")
        rule.onNodeWithTag("language.use").performScrollTo().performClick()
        rule.waitUntil(10_000) { ActiveLanguage.chosen?.key == "de" }
        rule.waitForIdle(); assertEquals("Abbrechen", cancel); rule.onNodeWithText("Sprachpaket importieren").assertExists()
        restart(); assertEquals("Abbrechen", cancel)
    }

    @Test fun aDamagedMessageIsNamedAndNothingCanBeInstalled() {
        rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) { LanguageOptions() } }
        val id = catalog.entries.entries.first { it.value.pattern != null }.key
        runBlocking { LanguageImport.check(context, """{"format":"chunks-language-pack","schema":1,"messages":{"common.cancel":"Abbrechen","$id":"{weg}"}}""") }
        rule.waitForIdle()
        rule.onNodeWithTag("language.refused").assertExists(); rule.onNodeWithText(id, substring = true).assertExists()
        rule.onAllNodesWithText("Install and use").assertCountEquals(0)
    }

    @Test fun theWholeSettingsPageWorksWithLongTextFromRightToLeft() {
        use(pseudo(rightToLeft = true))
        assertTrue(ActiveLanguage.current!!.rightToLeft)
        rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) { LanguageOptions() } }
        rule.onNodeWithTag("language.agent").performScrollTo().performClick()
        rule.onNodeWithTag("language.agent.language").performScrollTo().performTextReplacement("עברית")
        rule.onNodeWithTag("language.agent.review").performScrollTo().assertExists()
        assertTrue(AgentHelp.translationTask("עברית").importInstructions.length <= 2_000)
        assertTrue(AgentHelp.settingsTask.importInstructions.length <= 2_000)
        assertNotNull(PortableSettingsFile.parse(File("src/aya/household.json").readText()))
    }

    /** What servers, certificates and saved labels need stays as it is in every language. */
    @Test fun aLanguageNeverChangesWhatMachinesRead() {
        val request = io.github.gamesbyian.chunks.rpc.XmlRpcCodec.request("system.listMethods")
        use(pack("Marked", "de", *catalog.entries.filterValues { it.pattern == null }.map { (id, entry) -> id to "\u27E6${entry.english}\u27E7" }.toTypedArray()))
        assertEquals("\u27E6Cancel\u27E7", tr("common.cancel", "Cancel"))
        assertEquals(request, io.github.gamesbyian.chunks.rpc.XmlRpcCodec.request("system.listMethods"))
        assertTrue(request.startsWith("<?xml version=\"1.0\""))
        assertEquals(io.github.gamesbyian.chunks.engine.SslTorrentFixture.ROOT, io.github.gamesbyian.chunks.create.PeerCertificateRoot.read(io.github.gamesbyian.chunks.engine.SslTorrentFixture.ROOT.toByteArray()).pem)
    }

    @Test fun aRemoteLabelLosesItsPrefixInEveryLanguage() {
        val english = remoteLabel("Box")
        assertEquals("Remote · Box", english)
        use(pack("Deutsch", "de", "common.remote" to "Fern: {detail}"))
        assertEquals("Fern: Box", remoteLabel("Box"))
        assertEquals("Box", remoteLabel("Box").withoutRemotePrefix()); assertEquals("Box", english.withoutRemotePrefix())
        assertEquals("Box", "Box".withoutRemotePrefix())
    }
}
