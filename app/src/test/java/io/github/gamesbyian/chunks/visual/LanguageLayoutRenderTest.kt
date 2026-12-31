package io.github.gamesbyian.chunks.visual

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.AppTheme
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.ChunksTheme
import io.github.gamesbyian.chunks.ConnectionScreen
import io.github.gamesbyian.chunks.LanguageImport
import io.github.gamesbyian.chunks.LanguageOptions
import io.github.gamesbyian.chunks.PortableSettingsFilePanel
import io.github.gamesbyian.chunks.l10n.LanguagePack
import io.github.gamesbyian.chunks.l10n.LanguageStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A third more text than English, large letters and both directions: every action stays inside the screen and big enough to touch. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h3000dp-xhdpi")
class LanguageLayoutRenderTest {
    @get:Rule val rule = createComposeRule()
    private val context = RuntimeEnvironment.getApplication()

    private fun speak(rightToLeft: Boolean) {
        val catalog = LanguageImport.catalog(context)
        val pack = LanguagePack(LanguagePack.Identity("Pseudo", null, "x-pseudo", rightToLeft), "1", catalog.version,
            catalog.entries.mapValues { (_, entry) -> "⟦" + entry.english + " " + "lorem ".repeat(entry.english.length / 18) + "⟧" })
        assertTrue(LanguageStore.install(context, pack)); assertTrue(LanguageStore.choose(context, LanguageStore.installed.single()))
    }
    @Before @After fun english() { LanguageStore.choose(context, null); LanguageStore.installed.toList().forEach { LanguageStore.remove(context, it) } }

    private fun check(name: String, rightToLeft: Boolean, scale: Float, content: @Composable () -> Unit) {
        speak(rightToLeft)
        var direction: LayoutDirection? = null
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                ChunksTheme(AppTheme.DARK) { direction = LocalLayoutDirection.current; Surface(color = ChunksColors.Background) { content() } }
            }
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/language-$name.png")
        assertEquals(if (rightToLeft) LayoutDirection.Rtl else LayoutDirection.Ltr, direction)
        val root = rule.onRoot().fetchSemanticsNode().boundsInRoot
        val actions = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)).fetchSemanticsNodes()
        assertTrue(actions.size > 2)
        val least = 47.5f * context.resources.displayMetrics.density
        assertEquals(emptyList<String>(), actions.filter { it.boundsInRoot.left < root.left || it.boundsInRoot.right > root.right || it.boundsInRoot.width <= 0f ||
            it.touchBoundsInRoot.height < least }.map { "${it.config.getOrNull(SemanticsProperties.Text) ?: it.config.getOrNull(SemanticsProperties.ContentDescription)} ${it.boundsInRoot}" })
    }

    private val language: @Composable () -> Unit = { Column(Modifier.verticalScroll(rememberScrollState())) { LanguageOptions() } }
    private val settingsFile: @Composable () -> Unit = { Column(Modifier.verticalScroll(rememberScrollState())) { PortableSettingsFilePanel() } }
    private val connections: @Composable () -> Unit = {
        ConnectionScreen(endpoint = "", username = "", secret = io.github.gamesbyian.chunks.SecretDraft(), error = "x", loading = false,
            rememberLogin = true, savedLoginPresent = false, savedProfiles = emptyList(), credentialNotice = null,
            onRememberLogin = {}, onForgetLogin = {}, onSelectProfile = {}, onRenameProfile = { _, _ -> false },
            onForgetProfile = {}, onLocalZipReview = {}, onInspectSnapshot = {}, onLocalEngine = {},
            onEndpoint = {}, onUsername = {}, onConnect = {}, enableAdditionalProtocols = true) }

    @Test fun languageRightToLeft() = check("options-rtl", true, 1f, language)
    @Test fun languageLargeText() = check("options-large", false, 2f, language)
    @Test fun settingsFileRightToLeftLargeText() = check("settings-file-rtl-large", true, 1.6f, settingsFile)
    @Test fun connectionsRightToLeft() = check("connections-rtl", true, 1f, connections)
    @Test fun connectionsLargeText() = check("connections-large", false, 1.6f, connections)
}
