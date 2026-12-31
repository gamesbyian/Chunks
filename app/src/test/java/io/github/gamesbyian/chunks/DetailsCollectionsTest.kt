package io.github.gamesbyian.chunks

import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Actual canonical Details metadata slot, not an unconstrained pair of sibling cards. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class DetailsCollectionsTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val hash = "ef".repeat(20)
    private val serverScope = "https://seed.example/RPC2\u0000user"
    private val key = UnifiedTransferKey.of(EnvironmentId("collection-details-test"), hash)

    private fun detail(availability: EnvironmentAvailability) = UnifiedTransferDetails.resolve(key,
        listOf(EnvironmentTransferSnapshot(key.environment, availability, true, 100L,
            if (availability == EnvironmentAvailability.LOCKED) emptyList() else listOf(
                UnifiedTransferObservation(key, "Show S01", "Show S01", 100L, 500_000,
                    false, 0L, 0L, null)))), null, 110L)

    private fun waitText(text: String) {
        rule.waitUntil(10_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun inventoryCollectionNamesFollowTheExactScopeAndStoreChanges() {
        val store = TransferCollectionStore(context)
        val otherScope = "https://seed.example/RPC2\u0000another-user"
        val scope = mutableStateOf(serverScope)
        try {
            assertTrue(store.add(serverScope, hash, "First account"))
            assertTrue(store.add(otherScope, hash, "Other account"))
            rule.setContent {
                val inventory = rememberCollectionMemberships(store, scope.value, setOf(hash))
                Text(inventory?.get(hash)?.joinToString().orEmpty())
            }
            waitText("First account")
            rule.runOnIdle { scope.value = otherScope }
            waitText("Other account")
            rule.onNodeWithText("First account").assertDoesNotExist()

            assertTrue(store.remove(otherScope, hash, "Other account"))
            assertTrue(store.add(otherScope, hash, "Changed membership"))
            waitText("Changed membership")
            rule.onNodeWithText("Other account").assertDoesNotExist()
        } finally {
            store.remove(serverScope, hash, "First account")
            store.remove(otherScope, hash, "Other account")
            store.remove(otherScope, hash, "Changed membership")
        }
    }

    @Test fun anInventoryProjectsOnePreferenceObservationAcrossAnEdit() {
        val store = TransferCollectionStore(context)
        val local = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        assertTrue(store.add(serverScope, hash, "Remote"))
        assertTrue(store.add(local, hash, "Device"))
        val earlier = store.inventory()
        assertTrue(store.add(serverScope, hash, "New"))
        assertEquals(listOf("Remote"), earlier.forTransfer(serverScope, hash))
        assertEquals(listOf("Device"), earlier.forTransfer(local, hash))
        assertEquals(listOf("New", "Remote"), store.inventory().forTransfer(serverScope, hash))
    }

    @Test fun saveReplacesTheReviewedSetOnlyWhenEveryChangeIsValidAndAuthorized() {
        val store = TransferCollectionStore(context)
        assertTrue(store.add(serverScope, hash, "Old name"))
        val before = store.readForEdit(serverScope, hash)
        assertEquals(listOf("Old name"), before)
        fun save(additions: Set<String>, reviewed: List<String> = before, authorized: Boolean = true) =
            store.save(serverScope, hash, reviewed, setOf("Old name"), additions) { authorized }

        assertFalse(save(linkedSetOf("First valid addition", "\u202Eunsafe")))
        assertFalse(save(setOf("Replacement"), authorized = false))
        assertEquals(before, store.readForEdit(serverScope, hash))
        assertTrue(store.add(serverScope, hash, "Concurrent membership"))
        assertFalse(save(setOf("Replacement")))
        assertEquals(listOf("Concurrent membership", "Old name"), store.readForEdit(serverScope, hash))

        val fresh = store.readForEdit(serverScope, hash)
        assertTrue(save(setOf("Replacement", "Another addition"), reviewed = fresh))
        assertEquals(listOf("Another addition", "Concurrent membership", "Replacement"),
            TransferCollectionStore(context).readForEdit(serverScope, hash))
    }

    @Test fun organizeSearchAndRowsShareTheCurrentAccountsDisplayName() {
        val aliases = TransferAliasStore(context)
        val secondScope = "$serverScope "
        val scope = mutableStateOf(serverScope)
        val transfer = io.github.gamesbyian.chunks.rpc.RemoteTransfer(hash, "Original fixture", 100L, 0L, false, "/fixture")
        val oneResult = "Found 1 matching transfers in the loaded client view and selected collection. Page 1 of 1."
        try {
            assertTrue(aliases.save(serverScope, hash, "QuartzZephyr"))
            assertTrue(aliases.save(secondScope, hash, "VelvetOak"))
            rule.setContent { ChunksTheme { OrganizeScreen(listOf(transfer), scope.value, aliases, 0) } }
            waitText(oneResult)
            val search = hasText("Find a transfer to organize") and hasSetTextAction()
            LazyComposeActions.replaceText(rule, search, "zzzkxqvww")
            waitText("Found 0 matching transfers in the loaded client view and selected collection. Page 1 of 1.")
            LazyComposeActions.replaceText(rule, search, "QuartzZephyr")
            waitText(oneResult)
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("QuartzZephyr"))
            rule.onNodeWithText("Original torrent title: Original fixture").assertExists()

            rule.runOnIdle { scope.value = secondScope }
            rule.waitUntil(10_000) {
                runCatching {
                    rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("VelvetOak"))
                }.isSuccess
            }
            rule.onNodeWithText("QuartzZephyr").assertDoesNotExist()
        } finally {
            aliases.save(serverScope, hash, null)
            aliases.save(secondScope, hash, null)
        }
    }

    @Test fun membershipIsSavedUnderTheExactScopeOnly() {
        val store = TransferCollectionStore(context)
        val registry = CollectionNameRegistry(context)
        try {
            rule.setContent {
                ChunksTheme {
                    Surface {
                        UnifiedTransferDetailPanel(detail(EnvironmentAvailability.LIVE), "Test client",
                            onBack = {}, collections = { transfer ->
                                DetailsCollections(serverScope, transfer.key.infoHash, transfer.displayName)
                            })
                    }
                }
            }
            DetailsActions.section(rule, DetailsSection.COLLECTIONS)
            waitText("Collections: none")
            rule.onNodeWithText("Collections: none").performScrollTo().performClick()
            // A label is not necessarily the editable semantics node. Require the
            // production field tag, real SetText action and enabled state.
            val field = rule.onNodeWithTag("collection-name-input")
            field.performScrollTo().assertIsEnabled().assert(hasSetTextAction())
            field.performTextInput("Watch next")
            rule.onNodeWithText("Add").performScrollTo().assertIsEnabled().performClick()
            assertTrue("nothing is saved before Save", store.readForEdit(serverScope, hash).isEmpty())
            rule.onNodeWithTag(ChunksSemantics.MODAL).captureRoboImage("build/chunks-visual/details-collection-edit-412x892.png")
            rule.onNodeWithText("Save").performClick()
            waitText("Collections: Watch next")
            rule.onNodeWithTag(ChunksSemantics.MODAL).assertDoesNotExist()
            assertEquals(listOf("Watch next"), store.readForEdit(serverScope, hash))
            assertTrue("never written under the local scope",
                store.forTransfer(TransferCollectionStore.LOCAL_ENGINE_SCOPE, hash).isEmpty())
            rule.waitUntil(10_000) { registry.names(serverScope).contains("Watch next") }
            assertEquals(emptyList<String>(), registry.names(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
                .filter { it == "Watch next" })
            rule.onRoot().captureRoboImage("build/chunks-visual/details-collection-saved-412x892.png")
        } finally {
            store.remove(serverScope, hash, "Watch next")
            registry.forget(serverScope, "Watch next")
        }
    }

    @Test
    fun aSavedOriginalNameRulePrefillsTheEditorAndRequiresTheExistingMembershipSave() {
        val registry = CollectionNameRegistry(context)
        val store = TransferCollectionStore(context)
        assertTrue(registry.create(serverScope, "Series watchlist"))
        rule.setContent {
            ChunksTheme {
                Surface {
                    UnifiedTransferDetailPanel(detail(EnvironmentAvailability.LIVE), "Test client", onBack = {},
                        privateOwnerScope = serverScope, copyOwner = rememberDetailsTestOwner())
                }
            }
        }
        DetailsActions.section(rule, DetailsSection.COLLECTIONS)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_COLLECTIONS).performScrollTo().performClick()
        waitText("Manage Collection rules")
        rule.onNodeWithText("Manage Collection rules").performScrollTo().performClick()
        rule.onNodeWithText("Original name contains").performScrollTo().performTextInput("SHOW S01")
        rule.onNode(hasText("Series watchlist").and(androidx.compose.ui.test.isSelectable())).performScrollTo().performClick()
        rule.onNodeWithText("Save suggestion rule").performScrollTo().performClick()
        waitText("Suggested")
        val reopened = CollectionNameRegistry(context)
        assertEquals("Series watchlist", reopened.nameRules(serverScope)?.single()?.collection)
        assertTrue(reopened.nameRules(TransferCollectionStore.LOCAL_ENGINE_SCOPE).orEmpty().isEmpty())
        rule.onNode(hasText("Saved original-name rule matched", substring = true).and(isToggleable())).performScrollTo().performClick()
        assertTrue(store.readForEdit(serverScope, hash).isEmpty())
        rule.onNodeWithText("Save").performClick()
        waitText("Collections: Series watchlist")
        assertEquals(listOf("Series watchlist"), store.readForEdit(serverScope, hash))
    }

    @Test
    fun losingTheExactOwnerKeepsTheUnsavedSelectionButBlocksSaving() {
        val store = TransferCollectionStore(context)
        val registry = CollectionNameRegistry(context)
        val name = "Series watchlist"
        assertTrue(registry.create(serverScope, name))
        assertTrue(registry.saveNameRule(serverScope, "Show S01", name) { true })
        val selected = mutableStateOf(detail(EnvironmentAvailability.LIVE))
        val originalOwner = DetailCopyOwner("authorized fixture") { true }
        val owner = mutableStateOf<DetailCopyOwner?>(originalOwner)
        rule.setContent {
            ChunksTheme {
                Surface {
                    UnifiedTransferDetailPanel(selected.value, "Test client", onBack = {},
                        privateOwnerScope = serverScope, copyOwner = owner.value)
                }
            }
        }
        DetailsActions.section(rule, DetailsSection.COLLECTIONS)
        rule.onNodeWithTag(ChunksSemantics.DETAILS_COLLECTIONS).performScrollTo().performClick()
        waitText("Suggested")
        rule.onNode(hasText(name).and(isToggleable())).performScrollTo().performClick()
        rule.onNodeWithText("Save").assertIsEnabled()
        assertTrue(store.readForEdit(serverScope, hash).isEmpty())

        // The list goes out of date, for example while another app is in front. The selection stays, but
        // nothing can be saved without the current owner.
        rule.runOnIdle {
            selected.value = detail(EnvironmentAvailability.STALE)
            owner.value = null
        }
        waitText("Refresh or reconnect to edit collections. Your changes here are kept.")
        rule.onNode(hasText(name).and(isToggleable())).performScrollTo().assertIsOn().assertIsNotEnabled()
        rule.onNodeWithText("Save").assertIsNotEnabled()
        assertTrue(store.readForEdit(serverScope, hash).isEmpty())

        rule.runOnIdle {
            selected.value = detail(EnvironmentAvailability.LIVE)
            owner.value = originalOwner
        }
        rule.waitUntil(5_000) { runCatching { rule.onNodeWithText("Save").assertIsEnabled() }.isSuccess }
        rule.onNodeWithText("Save").performClick()
        waitText("Collections: $name")
        assertEquals(listOf(name), store.readForEdit(serverScope, hash))
        assertTrue(store.readForEdit(TransferCollectionStore.LOCAL_ENGINE_SCOPE, hash).isEmpty())
    }

    @Test
    fun oneSaveRemovesAndAddsTogetherAndCancelChangesNothing() {
        val store = TransferCollectionStore(context)
        assertTrue(store.add(serverScope, hash, "Old") && store.add(serverScope, hash, "Kept"))
        val confirmed = mutableListOf<List<String>>()
        rule.setContent { ChunksTheme { Surface {
            TransferCollectionEditor(hash, "Show S01", serverScope, store,
                availableCollections = listOf("Old", "Kept", "New"), title = null) { confirmed.add(it) }
        } } }
        fun change() {
            rule.onNodeWithTag(ChunksSemantics.DETAILS_COLLECTIONS).performClick()
            rule.onNode(hasText("Old").and(isToggleable())).performClick()
            rule.onNode(hasText("New").and(isToggleable())).performScrollTo().performClick()
        }
        waitText("Collections: Kept, Old")
        change()
        rule.onNodeWithText("Cancel").performClick()
        rule.waitForIdle()
        assertEquals(listOf("Kept", "Old"), store.readForEdit(serverScope, hash))
        assertTrue(confirmed.isEmpty())
        change()
        rule.onNodeWithText("Save").performClick()
        waitText("Collections: Kept, New")
        assertEquals(listOf("Kept", "New"), store.readForEdit(serverScope, hash))
        assertEquals(listOf(listOf("Kept", "New")), confirmed)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w320dp-h700dp-xhdpi")
    fun narrowLargeTextCollectionEditorIsReachableAndLockDiscardsDraft() {
        val selected = mutableStateOf(detail(EnvironmentAvailability.LIVE))
        rule.setContent {
            val original = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(original.density, 2f)) {
                ChunksTheme {
                    Surface {
                        UnifiedTransferDetailPanel(selected.value, "Test client", onBack = {},
                            collections = { transfer ->
                                DetailsCollections(serverScope, transfer.key.infoHash, transfer.displayName)
                            })
                    }
                }
            }
        }
        DetailsActions.section(rule, DetailsSection.COLLECTIONS)
        waitText("Collections: none")
        rule.onNodeWithText("Collections: none").performScrollTo().performClick()
        val field = rule.onNodeWithTag("collection-name-input")
        field.performScrollTo().assertIsEnabled().assert(hasSetTextAction())
        field.performTextInput("Unsaved draft")
        rule.onNodeWithText("Add").performScrollTo().assertIsEnabled()
        rule.onNodeWithTag(ChunksSemantics.MODAL).captureRoboImage("build/chunks-visual/details-collection-edit-320x700-200pct.png")
        rule.runOnIdle { selected.value = detail(EnvironmentAvailability.LOCKED) }
        rule.onNodeWithTag("collection-name-input").assertDoesNotExist()
        rule.onNodeWithText("Unsaved draft", substring = true).assertDoesNotExist()
        rule.runOnIdle { selected.value = detail(EnvironmentAvailability.LIVE) }
        waitText("Collections: none")
        rule.onNodeWithText("Collections: none").performScrollTo().performClick()
        rule.onNodeWithTag("collection-name-input").performScrollTo().assertIsEnabled()
            .assert(hasSetTextAction())
        rule.onNodeWithText("Unsaved draft", substring = true).assertDoesNotExist()
        assertTrue(TransferCollectionStore(context).readForEdit(serverScope, hash).isEmpty())
    }

    @androidx.compose.runtime.Composable
    private fun rememberDetailsTestOwner() = androidx.compose.runtime.remember { DetailCopyOwner("authorized fixture") { true } }
}
