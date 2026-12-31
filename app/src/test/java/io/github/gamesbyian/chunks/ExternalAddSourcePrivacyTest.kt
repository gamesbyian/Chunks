package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipDescription
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import org.junit.Assert.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Private source values must never escape via data-class default diagnostics. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExternalAddSourcePrivacyTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun grantedV2DocumentNeedsAnEligibleRouteAndKeepsTheOriginal() = runBlocking<Unit> {
        val bytes = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request("sample.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("sample.bin"), 32768) { ByteArray(32768).inputStream() }
        ), pieceLength = 16384), v2Only = true).torrent
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val uri = PickedDocumentFixture(context, temp.newFolder(), "application/x-bittorrent").document("test.torrent", bytes)
        val resolver = context.contentResolver
        val document = ExternalAddSource.TorrentDocument(uri)
        assertTrue(runCatching { document.review(resolver) }.isFailure)
        val reviewed = document.review(resolver, qBittorrentSelected = true)
        assertEquals(uri, reviewed.originalDocument)
        assertEquals(null, reviewed.preview.infoHashV1)
        assertEquals(64, reviewed.preview.v2InfoHash?.length)
        assertTrue(reviewed.bytes.contentEquals(bytes))
        val watched = ExternalAddSource.TorrentDocument(uri, PendingLocalAdd(reviewed.preview, bytes))
        assertTrue(runCatching { watched.review(resolver, qBittorrentSelected = true) }.isFailure)
    }

    @Test fun sharedRepresentationsKeepExactPrivateSourceAfterSchemeNormalization() {
        val url = "https://fixture.invalid/Exact/item.torrent?token=Private%2fValue"
        fun share(text: String, extra: String?): ExternalAddSource? {
            val clip = ClipData(ClipDescription("source", arrayOf("text/plain")),
                ClipData.Item(text, null, Uri.parse(url)))
            return ExternalAddSource.fromIntent(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                clipData = clip
                putExtra(Intent.EXTRA_TEXT, extra)
            })
        }
        val upper = "HTTPS://" + url.substringAfter("://")
        assertEquals(ExternalAddSource.TorrentLink(url), share(upper, " $upper "))
        assertEquals(null, share(url.replace("Exact", "exact"), url))
        assertEquals(null, share(upper, url.replace("%2f", "%2F")))
        assertEquals(null, share(upper, null))
    }

    @Test fun magnetTorrentLinkAndDocumentUriRenderOnlyNonSensitiveTypes() {
        val marker = "secret-passkey-123"
        val magnet = ExternalAddSource.Magnet(
            "magnet:?xt=urn:btih:" + "a".repeat(40) +
                "&tr=https%3A%2F%2Ftracker.example%2F" + marker)
        val link = ExternalAddSource.TorrentLink(
            "https://tracker.example/private/$marker/download.torrent")
        val doc = ExternalAddSource.TorrentDocument(
            Uri.parse("content://documents.example/user/$marker/private.torrent"))

        assertEquals("ExternalAddSource.Magnet(private)", magnet.toString())
        assertEquals("ExternalAddSource.TorrentLink(private)", link.toString())
        assertEquals("ExternalAddSource.TorrentDocument(private)", doc.toString())
        for (source in listOf(magnet, link, doc)) {
            assertFalse(source.toString().contains(marker))
            assertFalse(source.toString().contains("tracker.example"))
            assertFalse(source.toString().contains("content://"))
        }
        // Redacting the diagnostic representation cannot change the full,
        // exact source equality, hash or copy needed for safe Add precedence.
        assertEquals(magnet, magnet.copy())
        assertEquals(link, link.copy())
        assertEquals(doc, doc.copy())
        assertEquals(magnet.hashCode(), magnet.copy().hashCode())
    }
}
