package io.github.gamesbyian.chunks.media

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.ChunksTheme
import io.github.gamesbyian.chunks.InterruptedPreferences
import io.github.gamesbyian.chunks.SealingKeys
import io.github.gamesbyian.chunks.media.providers.TmdbProvider
import io.github.gamesbyian.chunks.media.ui.UnsavedMediaSettingsNotice
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Lookup consent and the saved key when Android shows a change in this process but never confirms it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaSettingsSavingTest {
    @get:Rule val compose = createComposeRule()
    private val context = InterruptedPreferences(ApplicationProvider.getApplicationContext())
    private val keys = object : SealingKeys {
        val secret: SecretKey = SecretKeySpec(ByteArray(32) { 7 }, "AES")
        override fun encryptionKey() = secret
        override fun decryptionKey(): SecretKey? = secret
        override fun erase() = error("unused")
    }
    private val key = "0123456789abcdef0123456789abcdef"

    private fun store(from: InterruptedPreferences = context) = MediaSettingsStore(from, keys)
    private fun media(from: InterruptedPreferences = context) = ChunksMedia::class.java
        .getDeclaredConstructor(android.content.Context::class.java).apply { isAccessible = true }.newInstance(from)

    private val http = FakeMediaHttp()
    private fun lookups(settings: () -> MediaPrivacySettings, credential: () -> String?): Int {
        val before = http.requests.size
        MediaEnrichmentService(listOf(TmdbProvider(credential)), http, InMemoryMediaQueryCache()).lookup(
            MediaRecognizer.recognize("The.Matrix.1999.1080p.BluRay.x264.mkv"), settings(), MediaNetworkState(true, false))
        return http.requests.size - before
    }

    @Test fun withdrawnConsentHoldsNowIsReportedAndRetriedAndAnUnsavedGrantNeverStarts() {
        val store = store()
        assertTrue("On by default", store.load().onlineLookupConsent)
        assertTrue(lookups(store::load) { key } > 0)
        context.failing = true
        assertFalse(store.save(store.load().copy(onlineLookupConsent = false)))
        assertFalse(store().load().onlineLookupConsent)
        assertEquals(0, lookups(store::load) { key })
        assertTrue(store.unconfirmed())
        assertFalse("Still failing", store.retry())
        context.failing = false
        assertTrue(store.retry())
        assertFalse(store.unconfirmed())
        assertFalse("A saved OFF survives a restart", store(context.restart()).load().onlineLookupConsent)

        context.failing = true
        assertFalse(store.save(store.load().copy(onlineLookupConsent = true, artworkOnMeteredNetwork = true)))
        assertFalse(store.load().onlineLookupConsent)
        assertFalse(store.load().artworkOnMeteredNetwork)
        assertEquals(0, lookups(store::load) { key })
        context.failing = false
        assertTrue(store.retry())
        assertTrue(store(context.restart()).load().onlineLookupConsent)
    }

    @Test fun everySwitchThatWasTurnedOffStaysOffAndNoneTurnsOnUnsaved() {
        val on = MediaPrivacySettings().copy(onlineLookupConsent = true, automaticLookup = true, showArtwork = true,
            downloadArtwork = true, artworkOnMeteredNetwork = true, largeListArtwork = true, showSimilarTransfers = true)
        val off = on.copy(onlineLookupConsent = false, automaticLookup = false, showArtwork = false,
            downloadArtwork = false, artworkOnMeteredNetwork = false, largeListArtwork = false, showSimilarTransfers = false)
        assertEquals(off, MediaSettingsStore.whileUnconfirmed(on, off))
        assertEquals(off, MediaSettingsStore.whileUnconfirmed(off, on))
    }

    @Test fun aRestartBeforeTheRetryBringsTheOldChoiceBackAsTheNoticeSays() {
        val store = store()
        assertTrue(store.setTmdbCredential(key))
        context.failing = true
        assertFalse(store.setTmdbCredential(null))
        assertFalse(store.save(store.load().copy(onlineLookupConsent = false)))
        val next = store(context.restart())
        assertTrue(next.load().onlineLookupConsent)
        assertEquals(key, next.tmdbCredential())
    }

    @Test fun aRemovedKeyIsNotUsedAgainAndAnUnsavedReplacementIsNotCalledSaved() {
        val store = store()
        assertTrue(store.setTmdbCredential(key))
        assertTrue(lookups(store::load, store::tmdbCredential) > 0)
        context.failing = true
        assertFalse(store.setTmdbCredential("f".repeat(32)))
        assertEquals("The saved key stays in use", key, store.tmdbCredential())
        assertFalse(store.setTmdbCredential(null))
        assertNull(store.tmdbCredential())
        assertNull(store().tmdbCredential())
        assertEquals(0, lookups(store::load, store::tmdbCredential))
        context.failing = false
        // Any later save also makes the removal durable.
        assertTrue(store.save(store.load().copy(showArtwork = false)))
        assertFalse(store.unconfirmed())
        assertNull(store(context.restart()).tmdbCredential())
    }

    @Test fun theNoticeStaysUntilTheSameChangeIsSaved() {
        val media = media()
        runBlocking { media.loadSettings() }
        context.failing = true
        media.updateSettings(MediaPrivacySettings(onlineLookupConsent = false))
        assertFalse(media.loadSettings().onlineLookupConsent)
        assertTrue(media.settingsUnsaved.value)
        compose.setContent { ChunksTheme { UnsavedMediaSettingsNotice(media) } }
        compose.onNodeWithText("would then come back", substring = true).assertExists()
        compose.onNodeWithText("Save this change again").performClick()
        compose.waitUntil(5_000) { runCatching { compose.onNodeWithText("Save this change again").assertExists() }.isSuccess }
        assertTrue(media.settingsUnsaved.value)
        context.failing = false
        compose.onNodeWithText("Save this change again").performClick()
        compose.waitUntil(5_000) { !media.settingsUnsaved.value }
        compose.onNodeWithText("Save this change again").assertDoesNotExist()
        assertFalse(media(context.restart()).loadSettings().onlineLookupConsent)
    }
}
