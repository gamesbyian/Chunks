package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Intent
import android.provider.DocumentsContract
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.ActivityOptionsCompat
import androidx.test.filters.SdkSuppress
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import io.github.gamesbyian.chunks.model.EnvironmentHue
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.TransferRowDensity
import io.github.gamesbyian.chunks.model.TransferRowField
import io.github.gamesbyian.chunks.model.TransferRowPresentation
import io.github.gamesbyian.chunks.model.UnifiedSortKey
import io.github.gamesbyian.chunks.model.UnifiedTransferFilter
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real controlled Android document provider, not physical picker or sign-in proof. */
@RunWith(AndroidJUnit4::class)
class PortableSetupDocumentInstrumentedTest {
    @get:Rule val rule = createComposeRule()

    @Test fun selectedDocumentReviewsBeforePrefillAndNeverWritesSource() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(FixtureDocumentsProvider.baseDir(context), "portable-setup-witness.json")
        val uri = DocumentsContract.buildDocumentUri(FixtureDocumentsProvider.authority(context), "root/${file.name}")
        val entry = PortableSetup.Entry(RemoteBackendKind.DELUGE, "Other account", "https://d.example.com/json")
        val bytes = PortableSetup.export(listOf(entry)).toByteArray(Charsets.UTF_8)
        var selected: PortableSetup.Entry? = null
        var opened = 0
        val registry = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
                                             options: ActivityOptionsCompat?) {
                    val intent = contract.createIntent(context, input)
                    assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
                    assertTrue(intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
                    opened++
                    dispatchResult(requestCode, uri)
                }
            }
        }
        try {
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
            rule.setContent {
                ChunksTheme {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                        androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier
                            .verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                            PortableSetupPanel(emptyList(), true) { selected = it }
                        }
                    }
                }
            }
            rule.onNodeWithTag("chunks.connections.portable_setup.import").performClick()
            rule.onNodeWithTag("chunks.connections.portable_setup.document").performScrollTo().performClick()
            rule.waitUntil(30_000) {
                rule.onAllNodes(hasText("Set up Other account…")).fetchSemanticsNodes().isNotEmpty()
            }
            rule.runOnIdle { assertNull(selected); assertEquals(1, opened) }
            assertArrayEquals(bytes, file.readBytes())
            rule.onNodeWithText("Set up Other account…").performScrollTo().performClick()
            rule.runOnIdle { assertEquals(entry, selected) }
            assertArrayEquals(bytes, file.readBytes())
        } finally {
            file.delete()
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 28)
    fun exportedAppearanceRoundTripsThroughTheRealDocumentProviderAndExplicitApply() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = FixtureDocumentsProvider.baseDir(context)
        val file = File(folder, "portable-appearance-witness.json")
        val uri = DocumentsContract.buildDocumentUri(FixtureDocumentsProvider.authority(context), "root/${file.name}")
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val views = CombinedViewPreferences(context)
        val colours = EnvironmentColourStore(context)
        val previousLayout = views.load()
        val (previousShow, previousHue) = colours.setupAppearance()
        val remote = EnvironmentId("a".repeat(64))
        val previousRemote = colours.load().chosen[remote]
        val exportLayout = UnifiedTransferQuery(sortKey = UnifiedSortKey.SIZE, groupByStatus = true,
            rowPresentation = TransferRowPresentation(textOnly = true, fields = setOf(TransferRowField.SIZE_BYTES),
                density = TransferRowDensity.COMPACT))
        val destinationLayout = UnifiedTransferQuery(scope = EnvironmentViewScope.Only(setOf(remote)),
            filter = UnifiedTransferFilter.STOPPED, sortKey = UnifiedSortKey.PEERS)
        val desired = PortableSetupAppearance(false, EnvironmentHue.PURPLE, exportLayout)
        val prefix = "chunks.connections.portable_setup"
        val window = AtomicReference<android.view.View>()
        val registry = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
                                             options: ActivityOptionsCompat?) {
                    val intent = contract.createIntent(context, input)
                    assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
                    assertTrue(intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
                    dispatchResult(requestCode, uri)
                }
            }
        }
        fun click(suffix: String) = LazyComposeActions.activateOnce(rule, hasTestTag("$prefix.$suffix"))
        try {
            assertTrue(views.save(exportLayout))
            assertTrue(colours.setShowEnvironmentColours(false))
            assertTrue(colours.choose(EnvironmentSnapshots.LOCAL, EnvironmentHue.PURPLE))
            assertTrue(colours.choose(remote, EnvironmentHue.CYAN))
            clipboard.clearPrimaryClip()
            rule.setContent {
                ChunksTheme {
                    val content = LocalView.current
                    SideEffect { window.set(content) }
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                        androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier
                            .verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                            PortableSetupPanel(emptyList(), true) { error("Appearance cannot sign in or open a profile") }
                        }
                    }
                }
            }
            click("include_appearance")
            click("export")
            rule.waitUntil(15_000) { rule.runOnIdle { window.get()?.hasWindowFocus() == true } }
            click("copy")
            rule.waitUntil(15_000) { rule.runOnIdle { clipboard.hasPrimaryClip() } }
            val text = rule.runOnIdle {
                val clip = checkNotNull(clipboard.primaryClip)
                assertTrue(clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                clip.getItemAt(0).text.toString()
            }
            assertEquals(PortableSetup.Parsed.Ok(emptyList(), 0, desired), PortableSetup.parse(text))
            assertFalse(text.contains(remote.value))
            val bytes = text.toByteArray(Charsets.UTF_8)
            folder.mkdirs()
            file.writeBytes(bytes)

            assertTrue(views.save(destinationLayout))
            assertTrue(colours.setShowEnvironmentColours(true))
            assertTrue(colours.choose(EnvironmentSnapshots.LOCAL, EnvironmentHue.CYAN))
            click("import")
            click("document")
            rule.waitUntil(30_000) { rule.onAllNodes(hasTestTag("$prefix.apply_appearance")).fetchSemanticsNodes().size == 1 }
            assertEquals(destinationLayout, views.load())
            assertTrue(colours.showEnvironmentColours())
            click("apply_appearance")
            rule.waitUntil(30_000) { PortableSetupAppearancePort(context).snapshot() == desired }
            assertEquals(destinationLayout.scope, views.load().scope)
            assertEquals(destinationLayout.filter, views.load().filter)
            assertEquals(EnvironmentHue.CYAN, colours.load().chosen[remote])
            assertArrayEquals(bytes, file.readBytes())
        } finally {
            file.delete()
            clipboard.clearPrimaryClip()
            views.save(previousLayout)
            colours.setShowEnvironmentColours(previousShow)
            if (previousHue == null) colours.restoreAutomatic(EnvironmentSnapshots.LOCAL)
            else colours.choose(EnvironmentSnapshots.LOCAL, previousHue)
            if (previousRemote == null) colours.restoreAutomatic(remote)
            else colours.choose(remote, previousRemote)
        }
    }

    @Test fun importedNotificationTemplateRemainsInactiveAfterExplicitSave() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = FixtureDocumentsProvider.baseDir(context)
        val file = File(folder, "portable-notification-template-witness.json")
        val uri = DocumentsContract.buildDocumentUri(FixtureDocumentsProvider.authority(context), "root/${file.name}")
        val pattern = PortableSetupRuleTemplate(LocalCompletionWatches.Event.NATIVE_FAILURE,
            LocalCompletionWatches.Rule.Match.ALL, charging = true, unmetered = false, wifi = false, battery = 63)
        val bytes = PortableSetup.export(emptyList(), rules = listOf(pattern)).toByteArray(Charsets.UTF_8)
        val store = LocalCompletionHistoryStore(context)
        val before = store.templates()
        val active = LocalCompletionNotices.watches.centre.value
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val prefix = "chunks.connections.portable_setup"
        val registry = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
                                             options: ActivityOptionsCompat?) {
                    val intent = contract.createIntent(context, input)
                    assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
                    assertTrue(intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
                    attempts.incrementAndGet()
                    dispatchResult(requestCode, uri)
                }
            }
        }
        fun click(suffix: String) = LazyComposeActions.activateOnce(rule, hasTestTag("$prefix.$suffix"))
        try {
            folder.mkdirs()
            file.writeBytes(bytes)
            rule.setContent {
                ChunksTheme {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                        androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier
                            .verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                            PortableSetupPanel(emptyList(), true) { error("Rule import cannot open a client connection") }
                        }
                    }
                }
            }
            click("import")
            click("document")
            rule.waitUntil(30_000) { rule.onAllNodes(hasTestTag("$prefix.apply_rules")).fetchSemanticsNodes().size == 1 }
            assertEquals(1, attempts.get())
            assertEquals(before, store.templates())
            assertEquals(active, LocalCompletionNotices.watches.centre.value)
            click("apply_rules")
            rule.waitUntil(30_000) { store.templates().size == before.size + 1 }
            val reloaded = LocalCompletionHistoryStore(context).templates()
            assertEquals(before, reloaded.dropLast(1))
            assertEquals(pattern.disabledTemplate(), reloaded.last().rule)
            assertEquals(active, LocalCompletionNotices.watches.centre.value)
            assertArrayEquals(bytes, file.readBytes())
        } finally {
            store.templates().filter { it !in before && it.rule == pattern.disabledTemplate() }
                .forEach { LocalCompletionNotices.deleteTemplate(context, it) }
            file.delete()
        }
    }
}
