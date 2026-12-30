package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalPlaceShortcutStoreTest {
    @Test fun exactPinAndBoundedRecentsPersistIndependently() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = LocalPlaceShortcutStore(context)
        val places = (1..10).map { index ->
            LocalPlaceChoice(LocalDownloadPlace(LocalPlaceKind.REMOVABLE_APP_STORAGE,
                File("/storage/local-$index/Downloads"), "SD card", "Test removable location"), null)
        }
        val keys = places.map { LocalPlaceShortcuts.key(it.place) }
        assertTrue(store.pin(places.first()))
        places.forEach { assertTrue(store.rememberChoice(it)) }
        assertTrue(store.rememberChoice(places[4]))

        val restored = LocalPlaceShortcutStore(context)
        val expected = LocalPlaceShortcuts(keys.first(), listOf(keys[4]) +
            keys.asReversed().filter { it != keys[4] }.take(7))
        val read = restored.read()
        assertEquals(expected, read)
        val missing = read.rows(listOf(places[1], places.first().copy(failure = "removed")))
        assertTrue(missing.first().pinned)
        assertFalse(missing.first().choice.verified)
        val rows = read.rows(places)
        assertEquals(places.first(), rows.single { it.pinned && it.choice.verified }.choice)
        assertEquals(listOf(keys.first()) + expected.recent + keys[1], rows.map { LocalPlaceShortcuts.key(it.choice.place) })
        assertFalse(restored.pin(places.last().copy(failure = "not writable")))
        assertTrue(restored.clearRecent())
        assertEquals(LocalPlaceShortcuts(keys.first()), restored.read())
        assertTrue(restored.pin(null))
        assertEquals(LocalPlaceShortcuts(), restored.read())
    }
}
