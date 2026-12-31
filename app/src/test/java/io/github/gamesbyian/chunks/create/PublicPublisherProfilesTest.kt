package io.github.gamesbyian.chunks.create

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PublicPublisherProfilesTest {
    private val store = PublicPublisherProfiles
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val row = PublicPublisherProfile("https://github.com/me/public", "me")

    @Test fun namingKeepsTheAccountAndCannotDuplicateItOrOverwriteStaleState() {
        val original = requireNotNull(store.change(context, emptyList(), row, true) { true })
        val file = java.io.File(context.noBackupFilesDir, "public-publishers.bin")
        val v1 = file.readBytes()
        for (invalid in listOf("a".repeat(65), "hide\u202Esite", "bad\nname")) {
            assertNull(store.rename(context, original, row, invalid) { true })
        }
        val named = requireNotNull(store.rename(context, original, row, "Café releases") { true })
        val saved = named.single()
        assertEquals(row.copy(label = "Café releases"), saved)
        assertEquals(named, store.read(context))
        assertNull(store.change(context, named, row, true) { true })
        assertNull(store.rename(context, original, row, "Stale") { true })
        var checks = 0
        assertNull(store.rename(context, named, saved, "Withdrawn") { ++checks == 1 })
        assertEquals(named, store.read(context))
        assertEquals(original, store.rename(context, named, saved, "") { true })
        assertArrayEquals(v1, file.readBytes())
    }

    @Test fun saveReopenAndRemoveWithoutStaleReplacementOrLostAuthorization() {
        val second = PublicPublisherProfile("https://code.example/me/public", "other")
        assertEquals(emptyList<PublicPublisherProfile>(), store.read(context))
        val saved = requireNotNull(store.change(context, emptyList(), row, true) { true })
        assertEquals(listOf(row), store.read(context))
        assertNull(store.change(context, emptyList(), second, true) { true })
        assertNull(store.change(context, saved, row, true) { true })
        var checks = 0
        assertNull(store.change(context, saved, second, true) { ++checks == 1 })
        assertEquals(saved, store.read(context))
        val both = requireNotNull(store.change(context, saved, second, true) { true })
        assertEquals(listOf(row, second), both)
        assertNull(store.change(context, saved, row, false) { true })
        assertEquals(listOf(second), store.change(context, both, row, false) { true })
        assertEquals(listOf(second), store.read(context))
    }

    @Test fun restoringTheSameProfilesDoesNotReviveAQueuedComparison() {
        val profiles = requireNotNull(store.change(context, emptyList(), row, true) { true })
        val initial = requireNotNull(store.review(context, profiles))
        assertTrue(initial.current())
        assertNull(store.review(context, emptyList()))

        val cleared = requireNotNull(store.change(context, profiles, row, false) { true })
        assertFalse(initial.current())
        assertEquals(profiles, store.change(context, cleared, row, true) { true })
        assertFalse(initial.current())
        assertTrue(requireNotNull(store.review(context, profiles)).current())
    }

    @Test fun rejectsSecretBearingRepositoryAndAccountFields() {
        for (bad in listOf("https://user:key@example.org/a/b", "https://example.org/a/b?token=secret",
            "https://example.org/a/b#secret", "http://example.org/a/b")) {
            assertTrue(runCatching { PublicPublisherProfile(bad, "me") }.isFailure)
        }
        assertTrue(runCatching { PublicPublisherProfile(row.repository, "me:secret") }.isFailure)
    }
}
