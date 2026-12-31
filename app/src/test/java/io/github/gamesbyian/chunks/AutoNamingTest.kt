package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.TransferAliasStore.AutomaticName
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The magic pencil: what it may name, what its undo gives back, and how taps are told apart. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w392dp-h800dp-mdpi")
class AutoNamingTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    /** Every read is a new instance over the same file, as after a restart. */
    private val store get() = TransferAliasStore(context)
    private val account = "https://box.example/RPC2\u0000ann"
    private val other = "https://box.example/RPC2\u0000bob"
    private fun hash(n: Int) = "%040x".format(n)
    private fun name(n: Int, alias: String = "Film $n (2001)", scope: String = account) =
        AutomaticName(scope, hash(n), "Film.$n.2001.1080p.mkv", alias)

    @Before fun reset() {
        context.getSharedPreferences("chunks_display_aliases_v1", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { InterfaceDisplay.choose(context, DisplayOption.NAMING_REMINDER, true) }
    }

    @Test fun onlyNeverRenamedTransfersAreNamedAndAccountsStayApart() {
        store.save(account, hash(1), "Mine")
        store.save(account, hash(2), "Mine too")
        store.save(account, hash(2), null)
        assertTrue(store.keepsOriginal(account, hash(2)))
        val result = store.saveAutomatic(listOf(name(1), name(2), name(3), name(4, alias = "Film.4.2001.1080p.mkv")), 10)
        assertEquals(TransferAliasStore.AutomaticResult(1, 3), result)
        assertEquals("Mine", store.get(account, hash(1)))
        assertNull(store.get(account, hash(2)))
        assertEquals("Film 3 (2001)", store.get(account, hash(3)))
        assertNull(store.get(other, hash(3)))
        assertEquals(10L, store.lastAutomaticNaming())
        // Choosing a name again ends the reset.
        store.save(account, hash(2), "Again")
        assertFalse(store.keepsOriginal(account, hash(2)))
    }

    @Test fun undoKeepsEveryLaterChoiceEvenWithTheSameWords() {
        store.save(other, hash(1), "Bob's")
        store.saveAutomatic((1..4).map(::name), 10)
        store.save(account, hash(1), "Film 1 (2001)")
        store.save(account, hash(2), null)
        store.save(account, hash(3), "Edited")
        assertEquals(TransferAliasStore.AutomaticResult(1, 3), store.undoAutomatic())
        assertEquals("Film 1 (2001)", store.get(account, hash(1)))
        assertNull(store.get(account, hash(2)))
        assertTrue(store.keepsOriginal(account, hash(2)))
        assertEquals("Edited", store.get(account, hash(3)))
        assertNull(store.get(account, hash(4)))
        assertFalse("undone is not the same as reset", store.keepsOriginal(account, hash(4)))
        assertEquals("Bob's", store.get(other, hash(1)))
        assertNull("once", store.undoAutomatic())
        assertEquals("open again", 1, store.saveAutomatic(listOf(name(4)), 20).changed)
    }

    @Test fun onlyABatchThatChangedSomethingReplacesTheLastOne() {
        store.saveAutomatic(listOf(name(1)), 10)
        assertEquals(0, store.saveAutomatic(listOf(name(1)), 20).changed)
        assertEquals(0, store.saveAutomatic(emptyList(), 30).changed)
        assertTrue(store.saveAutomatic(listOf(name(2)), 40) { false }.failed)
        assertEquals(10L, store.lastAutomaticNaming())
        assertTrue(store.hasAutomaticBatch())
        store.saveAutomatic(listOf(name(2)), 50)
        assertEquals(TransferAliasStore.AutomaticResult(1, 0), store.undoAutomatic())
        assertEquals("the earlier batch is superseded", "Film 1 (2001)", store.get(account, hash(1)))
        assertNull(store.get(account, hash(2)))
    }

    @Test fun theReminderReturnsAfterAWeekWithoutUseAndCanBeTurnedOff() {
        val week = NAMING_FAMILIAR_MS
        assertTrue(namingReminderDue(null, 5, true))
        assertFalse(namingReminderDue(5, 5 + week - 1, true))
        assertTrue(namingReminderDue(5, 5 + week, true))
        assertTrue("a clock set back", namingReminderDue(500, 5, true))
        assertFalse(namingReminderDue(null, 5, false))
    }

    private val box = EnvironmentId("box")
    private fun row(n: Int, original: String = "Film.$n.2001.1080p.mkv", pending: Boolean = false) = UnifiedTransferObservation(
        key = UnifiedTransferKey.of(box, hash(n)), displayName = original, originalName = original, sizeBytes = 1, progressPpm = 0,
        started = false, downloadBytesPerSecond = 0, uploadBytesPerSecond = 0, peers = 0, hasError = false,
        metadataPending = pending)

    @Test fun suggestionsComeFromTheSharedOwnersForMoreThanOnePageAndAbstain() {
        val rows = (1..230).map { row(it) } + row(300, "Holiday") + row(301, pending = true)
        val found = automaticNames(rows, mapOf(box to account), emptyMap(), store)
        assertEquals(230, found.size)
        assertEquals("Film 7 (2001)", found[6].alias)
        assertTrue(automaticNames(rows, emptyMap(), emptyMap(), store).isEmpty())
    }

    private fun show(now: () -> Long = { 1_000L }): AutoNaming {
        lateinit var naming: AutoNaming
        rule.setContent {
            val coroutines = androidx.compose.runtime.rememberCoroutineScope()
            naming = androidx.compose.runtime.remember { AutoNaming(context, coroutines, now) }
            ChunksTheme { AutoNameButton(naming, true) { NamingView(listOf(row(1), row(2)), mapOf(box to account)) { true } } }
        }
        rule.waitForIdle()
        return naming
    }

    private fun taps(count: Int) {
        rule.mainClock.autoAdvance = false
        repeat(count) { rule.onNodeWithContentDescription("Auto-name transfers").performClick(); rule.mainClock.advanceTimeBy(80) }
        rule.mainClock.autoAdvance = true
    }

    private fun reported(naming: AutoNaming, text: String) =
        try { rule.waitUntil(5_000) { naming.report?.text == text } }
        catch (late: androidx.compose.ui.test.ComposeTimeoutException) { throw AssertionError("Expected $text, was ${naming.report?.text}", late) }

    @Test fun firstUseExplainsAndCancelChangesNothingThenOneTapNames() {
        val naming = show()
        taps(1)
        rule.waitUntil(5_000) { naming.asking }
        rule.onNodeWithText("Names you chose or restored stay as they are.", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Cancel").performClick()
        rule.waitForIdle()
        assertNull(store.lastAutomaticNaming())
        assertNull(store.get(account, hash(1)))
        taps(2)
        rule.waitUntil(5_000) { naming.asking }
        rule.onNodeWithTag(ChunksSemantics.MODAL_APPLY).performClick()
        reported(naming, "Named 2 transfers")
        assertEquals("Film 1 (2001)", store.get(account, hash(1)))
        // The strip's own Undo, then the pencil without its explanation.
        rule.runOnIdle { naming.report!!.action!!.run() }
        reported(naming, "Restored 2 transfers")
        taps(1)
        reported(naming, "Named 2 transfers")
        assertFalse(naming.asking)
    }

    @Test fun threeTapsOnlyUndoAndTwoNameOnce() {
        runBlocking { InterfaceDisplay.choose(context, DisplayOption.NAMING_REMINDER, false) }
        val naming = show()
        taps(3)
        reported(naming, "No automatic naming to undo")
        assertNull(store.get(account, hash(1)))
        taps(2)
        reported(naming, "Named 2 transfers")
        store.save(account, hash(2), "Edited")
        taps(3)
        reported(naming, "Restored 1 transfer · 1 changed since and kept")
        assertEquals("Edited", store.get(account, hash(2)))
        assertFalse(naming.asking)
    }
}
