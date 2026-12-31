package io.github.gamesbyian.chunks

import android.content.Intent
import android.provider.DocumentsContract
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
        val bytes = PortableSetup.exportPlan(listOf(entry)).document().toString(2).toByteArray(Charsets.UTF_8)
        var selected: PortableSetup.Entry? = null
        var opened = 0
        val registry = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
                                             options: ActivityOptionsCompat?) {
                    val intent = contract.createIntent(context, input)
                    assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
                    assertEquals("any provider the person has", false, intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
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
                            PortableSetupPanel(emptyList(), true) { entry, _ -> selected = entry }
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
}
