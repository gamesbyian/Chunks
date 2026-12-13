package io.github.gamesbyian.chunks

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Large saved roster: wrapping source chips must not strand actual transfers.
 * Synthetic Compose/layout evidence only; no server auth or physical TalkBack.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w320dp-h700dp-mdpi")
class CombinedManyServersLargeTextTest {
    @get:Rule val rule = createComposeRule()
    private val fixture = CombinedManyServersFixture(rule)

    @Test fun twelveServerChoicesDoNotStrandLiveTransferAt320And200Percent() {
        fixture.show()
        // Privacy and search resolve off main, after a valid but incomplete
        // LazyColumn can already scroll. Observe the exact item before scrolling.
        rule.waitUntil(5_000) { fixture.transferIsInScrollableInventory() }
        val list = rule.onNodeWithTag(ChunksSemantics.TRANSFERS_SCREEN)
        list.performScrollToNode(hasText(fixture.transferTitle))
        rule.onNodeWithText(fixture.transferTitle).assertExists()
        val detail = "Details for ${fixture.transferTitle} on " + serverEnvironmentLabel(fixture.activeScope)
        list.performScrollToNode(androidx.compose.ui.test.hasContentDescription(detail))
        rule.onNodeWithContentDescription(detail).performClick()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_SCREEN).assertExists()
        rule.onNodeWithText("Exact infohash: ${fixture.hash}").assertDoesNotExist()
        rule.onNodeWithText("Show technical details").performScrollTo().performClick()
        rule.onNodeWithText("Exact infohash: ${fixture.hash}").performScrollTo().assertExists()
        // Saved accounts are restored read-only (at most one read each); that
        // never opens Details elsewhere, starts an engine or sends a command.
        assertTrue("Each saved account is read at most once", fixture.readEachSavedProfileAtMostOnce())
        assertNull(LocalEngineHolder.current())
    }

    @Test
    @Config(sdk = [35], qualifiers = "w412dp-h892dp-mdpi")
    fun finalSavedSourceChipCanBeSelectedWithoutRefetchingOrExecuting() {
        fixture.show()
        // The environment toggles are always visible (no Filters step). With many servers the
        // row scrolls horizontally; the final server stays reachable and toggles in place.
        rule.onNode(hasScrollToIndexAction())
            .performScrollToNode(androidx.compose.ui.test.hasTestTag(ChunksSemantics.TRANSFERS_ENVIRONMENT_TOGGLES))
        val last = androidx.compose.ui.test.hasContentDescription("Showing Remote · Seedbox 12", substring = true)
        rule.onNode(androidx.compose.ui.test.hasTestTag(ChunksSemantics.TRANSFERS_ENVIRONMENT_TOGGLES))
            .performScrollToNode(last)
        rule.onNode(last).performClick()
        rule.waitForIdle()
        rule.onNode(androidx.compose.ui.test.hasContentDescription("Hidden: Remote · Seedbox 12", substring = true)).assertExists()
        assertTrue("Toggling a chip never adds reads beyond one restore each",
            fixture.readEachSavedProfileAtMostOnce())
        assertNull(LocalEngineHolder.current())
    }
}

/** Controlled read-only inventory readiness at the original large-text boundary. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w320dp-h700dp-mdpi")
class CombinedPrivacyReadinessTest {
    @get:Rule val rule = createComposeRule()
    private val fixture = CombinedManyServersFixture(rule)

    @Test fun combinedScrollNeedsTheExactRowAfterPrivacyRead() {
        val privacyRead = HeldPrivacyRead()
        try {
            fixture.show(privacyRead)
            rule.waitUntil(5_000) { privacyRead.started.count == 0L }
            val list = rule.onNode(hasTestTag(ChunksSemantics.TRANSFERS_SCREEN) and hasScrollToIndexAction())
            list.assertExists()
            assertFalse("The row stays hidden before the privacy read", fixture.transferIsInScrollableInventory())
            val failure = assertThrows(AssertionError::class.java) {
                list.performScrollToNode(hasText(fixture.transferTitle))
            }
            assertTrue(failure.message.orEmpty().contains("No node found that matches"))
        } finally {
            privacyRead.release()
        }
        rule.waitUntil(5_000) { fixture.transferIsInScrollableInventory() }
        rule.onNodeWithTag(ChunksSemantics.TRANSFERS_SCREEN).performScrollToNode(hasText(fixture.transferTitle))
        rule.onNodeWithText(fixture.transferTitle).assertExists()
    }
}

private class CombinedManyServersFixture(private val rule: ComposeContentTestRule) {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    val hash = "e".repeat(40)
    val activeScope = "https://active.example/RPC2\u0000owner"
    val transferTitle = "Public completed archive"
    private val transferKey = UnifiedTransferKey.of(requireNotNull(EnvironmentSnapshots.serverIdOfAliasScope(activeScope)), hash)
    private val savedReads = AtomicInteger()
    private val profiles = (1..12).map { n ->
        val scope = "https://seed$n.example/RPC2\u0000owner"
        CombinedSavedProfile(
            EnvironmentSnapshots.serverId(scope.substringBefore('\u0000'), "owner").value,
            "Seedbox $n", scope,
            listOnly = { savedReads.incrementAndGet(); emptyList() })
    }

    fun show(privacyRead: HeldPrivacyRead? = null) {
        assertTrue(CombinedViewPreferences(context).save(UnifiedTransferQuery()))
        rule.setContent {
            val d = LocalDensity.current
            val uiContext = LocalContext.current
            val fixtureContext = remember(uiContext, privacyRead) { privacyRead?.wrap(uiContext) ?: uiContext }
            CompositionLocalProvider(LocalDensity provides Density(d.density, 2f), LocalContext provides fixtureContext) {
                ChunksTheme { Surface(color = ChunksColors.Background) {
                    CombinedTransfersScreen(
                        server = CombinedServerSource(
                            activeScope,
                            listOf(RemoteTransfer(hash, transferTitle,
                                1_024, 1_024, false, "/d", 0, null)),
                            stale = false, fullView = true,
                            observedAtEpochMillis = System.currentTimeMillis()
                        ),
                        savedProfiles = profiles,
                        onOpenLocal = {}, onOpenServer = {}, onBack = {}
                    )
                } }
            }
        }
    }

    fun transferIsInScrollableInventory(): Boolean = rule.combinedInventoryContains(transferKey)

    fun readEachSavedProfileAtMostOnce(): Boolean = savedReads.get() <= profiles.size
}

/** A composed Combined list can still be waiting for its off-main inventory inputs. */
internal fun ComposeContentTestRule.combinedInventoryContains(key: UnifiedTransferKey): Boolean {
    val inventory = onAllNodes(hasTestTag(ChunksSemantics.TRANSFERS_SCREEN))
        .fetchSemanticsNodes(atLeastOneRootRequired = false).singleOrNull() ?: return false
    val indexForKey = inventory.config.getOrNull(SemanticsProperties.IndexForKey) ?: return false
    // CombinedTransferGrouping uses the exact environment and full infohash as its row key.
    return runOnUiThread { indexForKey("row-${key.environment.value}${key.infoHash}") >= 0 }
}

private class HeldPrivacyRead {
    val started = CountDownLatch(1)
    private val released = CountDownLatch(1)
    private val current = AtomicReference<HeldPrivacyRead?>(this)

    fun release() {
        current.set(null)
        released.countDown()
    }

    fun wrap(base: Context): Context {
        val gate = current
        val app = object : ContextWrapper(base.applicationContext) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                if (name == "chunks_transfer_privacy_policy_v1" &&
                    Thread.currentThread() != Looper.getMainLooper().thread) {
                    gate.get()?.let {
                        it.started.countDown()
                        check(it.released.await(12, TimeUnit.SECONDS)) { "The control did not release its privacy read" }
                    }
                }
                return super.getSharedPreferences(name, mode)
            }
        }
        return object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = app
        }
    }
}
