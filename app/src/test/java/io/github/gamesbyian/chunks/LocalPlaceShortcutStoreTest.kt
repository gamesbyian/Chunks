package io.github.gamesbyian.chunks

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalPlaceShortcutStoreTest {
    @Test fun aFailedRecentWriteStaysHiddenUntilAConfirmedEditRepairsTheRoster() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backing = context.getSharedPreferences("place-shortcut-commit-fixture", Context.MODE_PRIVATE)
        var refuse = false
        var commits = 0
        val prefs = object : SharedPreferences by backing {
            override fun edit(): SharedPreferences.Editor {
                val editor = backing.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit(): Boolean {
                        commits++
                        return editor.commit() && !refuse
                    }
                }
            }
        }
        val fixture = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
        }
        val place = LocalPlaceChoice(LocalDownloadPlace(LocalPlaceKind.REMOVABLE_APP_STORAGE,
            File("/storage/test/Downloads"), "SD card", "Test removable location"), null)
        val pinned = LocalPlaceShortcuts(pinned = LocalPlaceShortcuts.key(place.place))
        val store = LocalPlaceShortcutStore(fixture)
        assertEquals(pinned, store.pin(place))
        assertEquals(pinned, store.pin(place))
        assertEquals(1, commits)

        refuse = true
        assertNull(store.rememberChoice(place))
        assertTrue(backing.contains("recent"))
        val reopened = LocalPlaceShortcutStore(fixture)
        assertEquals(pinned, reopened.read())

        refuse = false
        assertEquals(pinned, reopened.pin(place))
        assertFalse(backing.contains("recent"))
        assertEquals(3, commits)
        assertEquals(pinned, reopened.read())
    }

    @Test fun exactPinAndBoundedRecentsPersistIndependently() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = LocalPlaceShortcutStore(context)
        val places = (1..10).map { index ->
            LocalPlaceChoice(LocalDownloadPlace(LocalPlaceKind.REMOVABLE_APP_STORAGE,
                File("/storage/local-$index/Downloads"), "SD card", "Test removable location"), null)
        }
        val keys = places.map { LocalPlaceShortcuts.key(it.place) }
        assertEquals(LocalPlaceShortcuts(keys.first()), store.pin(places.first()))
        places.forEach { assertNotNull(store.rememberChoice(it)) }
        val updated = store.rememberChoice(places[4])

        val restored = LocalPlaceShortcutStore(context)
        val expected = LocalPlaceShortcuts(keys.first(), listOf(keys[4]) +
            keys.asReversed().filter { it != keys[4] }.take(7))
        assertEquals(expected, updated)
        val read = restored.read()
        assertEquals(expected, read)
        val missing = read.rows(listOf(places[1], places.first().copy(failure = "removed")))
        assertTrue(missing.first().pinned)
        assertFalse(missing.first().choice.verified)
        val rows = read.rows(places)
        assertEquals(places.first(), rows.single { it.pinned && it.choice.verified }.choice)
        assertEquals(listOf(keys.first()) + expected.recent + keys[1], rows.map { LocalPlaceShortcuts.key(it.choice.place) })
        assertNull(restored.pin(places.last().copy(failure = "not writable")))
        assertEquals(LocalPlaceShortcuts(keys.first()), restored.clearRecent())
        assertEquals(LocalPlaceShortcuts(keys.first()), restored.read())
        assertEquals(LocalPlaceShortcuts(), restored.pin(null))
        assertEquals(LocalPlaceShortcuts(), restored.read())
    }
}
