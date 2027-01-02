package io.github.gamesbyian.chunks

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransferShortcutsTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val hash = "c4".repeat(20)
    private val local = UnifiedTransferKey.of(EnvironmentSnapshots.LOCAL, hash)
    private val remote = UnifiedTransferKey.of(EnvironmentId("b".repeat(64)), hash)

    private fun row(key: UnifiedTransferKey, name: String, pending: Boolean = false) =
        UnifiedTransferObservation(key, name, name, 100L, 500_000, false,
            0L, 0L, null, metadataPending = pending)

    private fun source(transfer: UnifiedTransferObservation, availability: EnvironmentAvailability, time: Long = 100L) =
        EnvironmentTransferSnapshot(transfer.key.environment, availability, true, time, listOf(transfer))

    @Test fun aForgottenAccountLeavesNoPinOrRecentAndOthersStay() {
        val store = TransferShortcuts(context)
        val other = UnifiedTransferKey.of(EnvironmentId("c".repeat(64)), hash)
        for (key in listOf(local, remote, other)) {
            assertTrue(store.setPinned(key, true) { true }.saved)
            assertTrue(store.recordOpened(key) { true }.saved)
        }
        assertTrue(store.forgetAccount(remote.environment))
        val reopened = requireNotNull(TransferShortcuts(context).read())
        assertEquals(listOf(local, other), reopened.pins)
        assertEquals(listOf(other, local), reopened.recent)
    }

    @Test fun legacyPinsRemainAndHybridPinsNeedBothDigestsAfterReopen() {
        val store = TransferShortcuts(context)
        val id = io.github.gamesbyian.chunks.model.TorrentIdentity(hash, "a".repeat(64))
        val pair = UnifiedTransferKey.verified(local.environment, id)
        assertTrue(store.setPinned(remote, true) { true }.saved)
        assertTrue(store.setPinned(pair, true) { true }.saved)
        assertTrue(store.recordOpened(pair) { true }.saved)
        val reopened = requireNotNull(TransferShortcuts(context).read())
        assertEquals(listOf(remote, pair), reopened.pins)
        assertEquals(listOf(pair), reopened.recent)
        val changed = UnifiedTransferKey.verified(local.environment, id.copy(v2 = "a".repeat(63) + "b"))
        for (other in listOf(local, changed)) {
            val sources = listOf(source(row(other, "Different"), EnvironmentAvailability.LIVE))
            assertNull(TransferShortcuts.resolve(listOf(reopened.pins.last()), sources, 101)[reopened.pins.last()])
        }
    }

    @Test fun exactProfilesStayIndependentThroughBoundedRecentsAndClear() {
        val store = TransferShortcuts(context)
        assertTrue(store.setPinned(local, true) { true }.saved)
        assertFalse(store.setPinned(remote, true) { false }.saved)
        assertTrue(store.setPinned(remote, true) { true }.saved)
        assertTrue(store.recordOpened(remote) { true }.saved)
        assertFalse(store.recordOpened(local) { false }.saved)
        assertEquals(listOf(remote), TransferShortcuts(context).read()?.recent)
        assertTrue(store.recordOpened(local) { true }.saved)
        assertEquals(listOf(local, remote), TransferShortcuts(context).read()?.recent)
        repeat(TransferShortcuts.MAX_RECENT + 2) { index ->
            val another = UnifiedTransferKey.of(local.environment, "%040x".format(index))
            assertTrue(store.recordOpened(another) { true }.saved)
        }
        assertEquals(TransferShortcuts.MAX_RECENT, store.read()?.recent?.size)
        assertFalse(store.read()?.recent?.contains(remote) == true)
        assertTrue(store.clearRecents().saved)
        assertEquals(TransferShortcuts.Snapshot(listOf(local, remote)), TransferShortcuts(context).read())
        assertFalse(store.removePinned(listOf(remote)) { false }.saved)
        assertTrue(store.removePinned(listOf(remote)) { true }.saved)
        assertEquals(listOf(local), store.read()?.pins)
    }

    @Test fun oneObservedEditKeepsTheConfirmedSnapshotWhenCommitExposesAnUnconfirmedValue() {
        val backing = context.getSharedPreferences("shortcut-edit-fixture", Context.MODE_PRIVATE)
        var reads = 0
        var refuse = false
        val writes = mutableListOf<String>()
        val prefs = object : SharedPreferences by backing {
            override fun getString(key: String?, defValue: String?): String? {
                reads++
                return backing.getString(key, defValue)
            }

            override fun edit(): SharedPreferences.Editor {
                val editor = backing.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String, value: String?): SharedPreferences.Editor {
                        writes += key
                        editor.putString(key, value)
                        return this
                    }

                    override fun commit(): Boolean = editor.commit() && !refuse
                }
            }
        }
        val fixture = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
        }
        val first = TransferShortcuts(fixture)
        val confirmed = TransferShortcuts.Snapshot(pins = listOf(local))
        assertEquals(TransferShortcuts.Edit(true, confirmed), first.setPinned(local, true) { true })
        assertEquals(2, reads)
        assertEquals(listOf("pins"), writes)

        refuse = true
        assertEquals(TransferShortcuts.Edit(false, confirmed), first.recordOpened(remote) { true })
        assertFalse(backing.getString("recent", "").isNullOrEmpty())
        val reopened = TransferShortcuts(fixture)
        assertEquals(confirmed, reopened.read())
        assertEquals(4, reads)

        refuse = false
        writes.clear()
        val repaired = confirmed.copy(recent = listOf(local))
        assertEquals(TransferShortcuts.Edit(true, repaired), reopened.recordOpened(local) { true })
        assertEquals(listOf("pins", "recent"), writes)
        assertEquals(repaired, reopened.read())
    }

    @Test fun resolutionUsesLiveCompleteExactRosterWithoutLookingUpASameHashElsewhere() {
        val reference = row(local, "Local title")
        val other = row(remote, "Other client")
        val live = source(reference, EnvironmentAvailability.LIVE)
        val locked = source(other, EnvironmentAvailability.LOCKED)
        assertEquals(reference, TransferShortcuts.resolve(listOf(local), listOf(live, locked), 110L)[local])
        assertNull(TransferShortcuts.resolve(listOf(remote), listOf(live, locked), 110L)[remote])
        assertNull(TransferShortcuts.resolve(listOf(remote), listOf(live), 110L)[remote])
        assertNull(TransferShortcuts.resolve(listOf(local), listOf(live.copy(inventoryComplete = false)), 110L)[local])
        assertNull(TransferShortcuts.resolve(listOf(local), listOf(live), 100L + EnvironmentSnapshots.SERVER_INVENTORY_FRESH_MS + 1)[local])
        assertNull(TransferShortcuts.resolve(listOf(local),
            listOf(source(row(local, "Acquiring metadata", true), EnvironmentAvailability.LIVE)), 110L)[local])
    }

    @Test fun resolvingPinsAndRecentsWalksEachExactRosterOnce() {
        val rows = List(120) { index ->
            val key = UnifiedTransferKey.of(local.environment, index.toString(16).padStart(40, '0'))
            row(key, "Transfer $index")
        }
        var reads = 0
        val counted = object : AbstractList<UnifiedTransferObservation>() {
            override val size = rows.size
            override fun get(index: Int): UnifiedTransferObservation = rows[index].also { reads++ }
        }
        val roster = EnvironmentTransferSnapshot(local.environment, EnvironmentAvailability.LIVE, true, 100L, counted)
        val keys = rows.takeLast(TransferShortcuts.MAX_PINS + TransferShortcuts.MAX_RECENT).map { it.key }
        reads = 0

        assertEquals(keys.toSet(), TransferShortcuts.resolve(keys, listOf(roster), 110L).keys)
        assertEquals(rows.size, reads)
        assertTrue(TransferShortcuts.resolve(keys, listOf(roster, roster), 110L).isEmpty())
        assertEquals(rows.size, reads)
    }

    @Test fun canonicalDetailsPinsAndTheShortcutHidesUnavailableNamesAcrossExactProfiles() {
        val store = TransferShortcuts(context)
        assertTrue(store.setPinned(remote, true) { true }.saved)
        val fromLocal = row(local, "Device fixture")
        val fromRemote = row(remote, "Other profile fixture")
        val selected = mutableStateOf<UnifiedTransferKey?>(local)
        val localVisible = mutableStateOf(true)
        rule.setContent {
            val localSource = source(fromLocal,
                if (localVisible.value) EnvironmentAvailability.LIVE else EnvironmentAvailability.LOCKED)
            val sources = listOf(localSource, source(fromRemote, EnvironmentAvailability.LIVE))
            ChunksTheme {
                val key = selected.value
                if (key == null) Column(Modifier.verticalScroll(rememberScrollState())) {
                    TransferShortcutControls(
                        resolve = { TransferShortcuts.resolve(it, sources, 110L) },
                        label = { if (it == local.environment) "Local Device" else "Second client" },
                        onOpen = { selected.value = it }
                    )
                } else {
                    val detail = UnifiedTransferDetails.resolve(key, sources, null, 110L)
                    UnifiedTransferDetailPanel(detail, "Test fixture", onBack = { selected.value = null },
                        copyOwner = DetailCopyOwner(key) { selected.value == key && localVisible.value })
                }
            }
        }
        fun waitText(label: String) = rule.waitUntil(10_000) {
            rule.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        }
        fun pin(label: String) = rule.onNodeWithContentDescription(label)
        rule.waitUntil(10_000) { runCatching { pin("Pin transfer").assertExists() }.isSuccess }
        pin("Pin transfer").performScrollTo().performClick()
        rule.waitUntil(10_000) { runCatching { pin("Unpin transfer").assertExists() }.isSuccess }
        assertEquals(listOf(remote, local), store.read()?.pins)
        assertEquals(listOf(local), store.read()?.recent)
        rule.runOnIdle { selected.value = null }
        waitText("Other profile fixture")
        rule.runOnIdle { localVisible.value = false }
        rule.onNodeWithText("Device fixture").assertDoesNotExist()
        rule.onNodeWithText("Some pinned transfers are unavailable.").assertExists()
        rule.onNodeWithText("Other profile fixture").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(remote, selected.value); selected.value = null }
        waitText("Clear recent transfers")
        rule.onNodeWithText("Clear recent transfers").performScrollTo().performClick()
        waitText("Recent transfers cleared.")
        assertEquals(TransferShortcuts.Snapshot(listOf(remote, local)), store.read())
    }

    @Test fun matchingLabelAndNameShowTheExactHashAndDisambiguateIdenticalHashesAcrossClients() {
        val store = TransferShortcuts(context)
        val sameName = UnifiedTransferKey.of(local.environment, "de".repeat(20))
        val unique = UnifiedTransferKey.of(local.environment, "fa".repeat(20))
        val transfers = listOf(row(local, "Repeated fixture"), row(sameName, "Repeated fixture"),
            row(remote, "Repeated fixture"), row(unique, "Unique fixture"))
        transfers.forEach { assertTrue(store.setPinned(it.key, true) { true }.saved) }
        var opened: UnifiedTransferKey? = null
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    TransferShortcutControls(resolve = { keys -> transfers.filter { it.key in keys }.associateBy { it.key } },
                        label = { "Same client label" }, onOpen = { opened = it })
                }
            }
        }
        val id = "Connection ID ${remote.environment.value}"
        rule.waitUntil(10_000) { rule.onAllNodesWithText(id).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Info hash ${unique.infoHash}").assertDoesNotExist()
        rule.onNodeWithText("Info hash ${sameName.infoHash}").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(sameName, opened) }
        rule.onNodeWithText(id).performScrollTo().performClick()
        rule.runOnIdle { assertEquals(remote, opened) }
    }

    /** One stored pin of one exact transfer, whoever changes it, and a reason where it can't be changed. */
    @Test fun thePinFollowsTheStoreAndNamesWhyItCannotChange() {
        val store = TransferShortcuts(context)
        val twin = UnifiedTransferKey.of(EnvironmentId("other"), local.infoHash)
        val said = mutableListOf<String>()
        var allowed = true
        lateinit var pins: TransferPins
        rule.setContent { pins = rememberTransferPins() }
        fun pin(key: UnifiedTransferKey) = rule.runOnIdle { pins.of(row(key, "Fixture"), { allowed }) { said += it } }
        fun waitPinned(key: UnifiedTransferKey, on: Boolean) = rule.waitUntil(10_000) { pin(key).let { it.pinned == on && !it.busy } }
        waitPinned(local, false)
        pin(local).toggle()
        waitPinned(local, true)
        assertEquals(listOf(local), store.read()?.pins)
        assertEquals("the same torrent on another client", false, pin(twin).pinned)
        assertTrue(store.setPinned(local, false) { true }.saved)
        waitPinned(local, false)
        allowed = false
        pin(local).toggle()
        rule.waitForIdle()
        assertEquals(emptyList<UnifiedTransferKey>(), store.read()?.pins)
        allowed = true
        repeat(TransferShortcuts.MAX_PINS) { assertTrue(store.setPinned(UnifiedTransferKey.of(local.environment, "%040x".format(it + 1)), true) { true }.saved) }
        rule.waitUntil(10_000) { pin(local).problem != null }
        pin(local).toggle()
        assertEquals(listOf("The pinned transfer list is full."), said)
        assertEquals(TransferShortcuts.MAX_PINS, store.read()?.pins?.size)
    }
}
