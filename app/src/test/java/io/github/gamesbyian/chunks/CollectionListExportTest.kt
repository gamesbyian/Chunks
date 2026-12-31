package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import io.github.gamesbyian.chunks.model.CollectionNameRegistryRules
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CollectionListExportTest {
    @get:Rule val rule = createComposeRule()

    @Test fun failedNameWriteRestoresTheLastConfirmedList() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val registry = CollectionNameRegistry(context)
        val scope = "collection-name-durable"
        assertTrue(registry.create(scope, "Saved"))
        val failing = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val prefs = context.getSharedPreferences(name, mode)
                return object : SharedPreferences by prefs {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = prefs.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun commit(): Boolean {
                                editor.commit()
                                return false
                            }
                        }
                    }
                }
            }
        }
        assertFalse(CollectionNameRegistry(failing).create(scope, "Unconfirmed"))
        assertEquals(listOf("Saved"), registry.names(scope))
        assertFalse(registry.create(scope, "Another"))
    }

    @Test fun malformedStoredNamesAreNotOverwrittenByAnEdit() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scope = "collection-name-malformed"
        val key = "scope_" + java.security.MessageDigest.getInstance("SHA-256")
            .digest(scope.toByteArray()).toHexString()
        val prefs = context.getSharedPreferences("chunks_collection_names_v1", Context.MODE_PRIVATE)
        prefs.edit().putString(key, "different type").commit()
        val registry = CollectionNameRegistry(context)
        assertFalse(registry.create(scope, "Would replace the unreadable record"))
        assertEquals("different type", prefs.getString(key, null))
    }

    @Test fun confirmedMembershipsRegisterInOneWriteAndStopAtCapacity() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val commits = AtomicInteger()
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val prefs = super.getSharedPreferences(name, mode)
                return object : SharedPreferences by prefs {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = prefs.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putStringSet(key: String, values: MutableSet<String>?) = apply {
                                editor.putStringSet(key, values)
                            }

                            override fun commit(): Boolean {
                                commits.incrementAndGet()
                                return editor.commit()
                            }
                        }
                    }
                }
            }
        }
        val registry = CollectionNameRegistry(context)
        val original = CollectionMembershipRules.ordered(
            (1..CollectionNameRegistryRules.MAX_NAMES - 2).map { "Shelf $it" }
        )
        val scope = "confirmed-memberships-test"
        assertTrue(registry.importNames(scope, emptyList(), original) { true })
        commits.set(0)

        val confirmed = listOf("SHELF 1", " ", "Audio", "AUDIO", "Books", "Too many")
        val expected = CollectionMembershipRules.ordered(original + listOf("Audio", "Books"))
        assertEquals(expected, registry.registerConfirmedNames(scope, confirmed))
        assertEquals(expected, CollectionNameRegistry(app).names(scope))
        assertEquals(1, commits.get())
        assertEquals(expected, registry.registerConfirmedNames(scope, confirmed))
        assertEquals(1, commits.get())
        assertTrue(CollectionNameRegistry(app).names("another-client").isEmpty())
    }

    @Test fun exactFilteredNamesRoundTripAndChangedScopeContentsBlockCopy() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val registry = CollectionNameRegistry(context)
        val scope = "test-collection-export"
        val selected = listOf("Audio", "Audiobooks")
        assertTrue(registry.importNames(scope, emptyList(), selected + "Private") { true })
        val names = registry.names(scope)
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                CollectionListExport(scope, registry, names, selected)
            }
        } }
        fun review() = rule.onNodeWithText("Review copying 2 displayed names").performScrollTo().performClick()
        review()
        rule.onNodeWithText("Copy reviewed names").performScrollTo().performClick()
        rule.runOnIdle {
            val text = clipboard.primaryClip!!.getItemAt(0).text.toString()
            assertEquals("Audio\nAudiobooks", text)
            val additions = requireNotNull(CollectionNameRegistryRules.additions(emptyList(), text))
            assertTrue(registry.importNames("other-client", emptyList(), additions) { true })
            assertEquals(selected, registry.names("other-client"))
            clipboard.clearPrimaryClip()
        }
        review()
        assertTrue(registry.forget(scope, "Audio"))
        rule.onNodeWithText("Copy reviewed names").performScrollTo().performClick()
        rule.runOnIdle { assertNull(clipboard.primaryClip) }
    }
}
