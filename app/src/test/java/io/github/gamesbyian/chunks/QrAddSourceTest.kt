package io.github.gamesbyian.chunks

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class QrAddSourceTest {
    private val edge = 240
    private val magnet = "magnet:?xt=urn:btih:" + "a".repeat(40)

    @Test fun releaseQrRequiresAnExactPublicReleasePathAndNoCredentials() {
        fun decode(code: String) = PublicQr.RELEASE.preview(QrAddDecoder.read(image(code), edge, edge))
        val path = "/me/repo/releases/tag/v1.2"
        for (host in listOf("github.com", "code.example")) {
            val url = "https://$host$path"
            assertEquals(QrAddSource.Link(url), decode(url))
            for (invalid in listOf("$url?token=secret", "$url#fragment", "https://me@$host$path",
                "$url/file", "https://$host/me/repo", "https://$host/share.atom", magnet)) {
                assertEquals(QrAddSource.UnsupportedLink, decode(invalid))
            }
        }
    }

    @Test fun atomQrReviewOnlyStagesAnUnsignedHttpsAddress() {
        val address = "https://seed.example/exports/feed-1.atom"
        fun decode(code: String) = PublicQr.ATOM.preview(QrAddDecoder.read(image(code), edge, edge))
        assertEquals(QrAddSource.Link(address), decode(address))
        for (other in listOf(magnet, "$address?token=x", "$address#fragment",
            "https://user@seed.example/export", "https://seed.example/%2e%2e/feed",
            "http://seed.example/feed")) {
            assertEquals(QrAddSource.UnsupportedLink, decode(other))
        }
    }

    @Test fun onlyAnExplicitLocalScanCanStageTheExactBrowserDefinition() {
        val code = javaClass.getResource("/browser-peer-code.txt")!!.readText().trim()
        val link = image("https://peer.example/#$code")
        assertEquals(QrAddSource.UnsupportedLink, QrAddDecoder.read(link, edge, edge))
        val linked = QrAddDecoder.read(link, edge, edge, true) as QrAddSource.BrowserDefinition
        assertEquals("01dd74b7f34b9ee6f8cce17fdfc2cf96d45f9e58", linked.draft.preview.expectedHash)
        val pixels = image(code)
        assertEquals(QrAddSource.UnsupportedLink, QrAddDecoder.read(pixels, edge, edge))
        val decoded = QrAddDecoder.read(pixels, edge, edge, localDraft = true) as QrAddSource.BrowserDefinition
        assertEquals("01dd74b7f34b9ee6f8cce17fdfc2cf96d45f9e58", decoded.draft.preview.expectedHash)
        assertEquals(null, decoded.draft.originalDocument)
        assertFalse(decoded.toString().contains("example.bin"))
        assertEquals(QrAddSource.UnsupportedLink, QrAddDecoder.read(image(code.dropLast(9)), edge, edge, true))
    }

    @Test fun aRealQrBitmapSuppliesTheExactValidatedMagnetAndSignedLink() {
        val magnetWithTracker = "$magnet&tr=https%3A%2F%2Ftracker.example%2Fa%3Fsecret%3Dtoken"
        val magnetSource = QrAddDecoder.read(image(magnetWithTracker), edge, edge) as QrAddSource.Link
        assertEquals(magnetWithTracker, magnetSource.value)
        assertFalse(magnetSource.toString().contains("token"))

        val signedTorrent = "https://seed.example/path/data.torrent?sig=Ab%2Bc%2Fz&key=exact"
        val linkSource = QrAddDecoder.read(image(signedTorrent), edge, edge) as QrAddSource.Link
        assertEquals(signedTorrent, linkSource.value)
        assertFalse(linkSource.toString().contains("seed.example"))
    }

    @Test fun btmhKeepsTheRequiredDigestAndSignedSourceTogether() {
        val topic = "magnet:?xt=urn:btmh:1220" + "a".repeat(64)
        val link = topic + "&xs=https%3A%2F%2Fseed.example%2Ffile.torrent%3Ftoken%3Da%252Bb"
        val source = QrAddDecoder.read(image(link), edge, edge) as QrAddSource.Link
        assertEquals(link, source.value)
        assertFalse(source.toString().contains("token"))
        assertEquals(topic, (QrAddDecoder.read(image(topic), edge, edge) as QrAddSource.Link).value)
        assertEquals(QrAddSource.UnsupportedLink, QrAddDecoder.read(image(topic + "&so=1"), edge, edge))
        assertEquals(QrAddSource.UnsupportedLink, QrAddDecoder.read(image(link + "&so=1"), edge, edge))
    }

    @Test fun onlyLocalReviewCanCarrySelectiveV2PeerAndExactSourceCodes() {
        val topic = "magnet:?xt=urn:btmh:1220" + "b".repeat(64)
        for (base in listOf(topic, "$topic&xs=https%3A%2F%2Fseed.example%2Fa.torrent%3Fsig%3Dprivate")) {
            val text = "$base&so=1-3%2C5"
            val pixels = image(text)
            assertEquals(QrAddSource.UnsupportedLink, QrAddDecoder.read(pixels, edge, edge))
            val draft = QrAddDecoder.read(pixels, edge, edge, localDraft = true) as QrAddSource.Link
            assertEquals(text, draft.value)
            assertFalse(draft.toString().contains("sig"))
            for (bad in listOf("$text&so=7", "$base&so=3-1")) {
                assertEquals(QrAddSource.UnsupportedLink, QrAddDecoder.read(image(bad), edge, edge, localDraft = true))
            }
        }
    }

    @Test fun aSingleUnsupportedCodeAndAnEmptyImageAreDistinguished() {
        assertEquals(QrAddSource.UnsupportedLink, QrAddDecoder.read(image("file:///tmp/download.torrent"), edge, edge))
        assertEquals(QrAddSource.UnsupportedLink,
            QrAddDecoder.read(image("http://example.com/file.torrent"), edge, edge))
        assertEquals(QrAddSource.UnsupportedLink, QrAddDecoder.read(image("magnet:?xt=urn:btih:bad"), edge, edge))
        assertEquals(QrAddSource.NoCode, QrAddDecoder.read(IntArray(edge * edge) { WHITE }, edge, edge))
        assertEquals(QrAddSource.UnreadableImage, QrAddDecoder.read(IntArray(3), Int.MAX_VALUE, 2))
    }

    @Test fun aBitmapWithTwoCodesCannotChooseOneForTheUser() {
        val left = image(magnet)
        val right = image("https://seed.example/path/data.torrent")
        val width = edge * 2
        val image = IntArray(width * edge)
        for (y in 0 until edge) {
            left.copyInto(image, y * width, y * edge, (y + 1) * edge)
            right.copyInto(image, y * width + edge, y * edge, (y + 1) * edge)
        }
        assertEquals(QrAddSource.MultipleCodes, QrAddDecoder.read(image, width, edge))
    }

    private fun image(value: String): IntArray {
        val qr = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, edge, edge)
        return IntArray(edge * edge) { index -> if (qr.get(index % edge, index / edge)) BLACK else WHITE }
    }

    private companion object {
        const val WHITE = -1
        const val BLACK = -0x1000000
    }
}
