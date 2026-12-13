package io.github.gamesbyian.chunks.discovery

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiscoveryV2Test {
    private val hash = "a".repeat(63) + "b"
    private val magnet = "magnet:?xt=urn:btmh:1220$hash"

    private fun entry(fields: String): FeedEntry {
        val xml = "<rss><channel><item><title>Sample</title>$fields</item></channel></rss>"
        return (FeedParser.parse(xml.toByteArray()) as FeedParse.Parsed).entries.single()
    }

    @Test fun fullTopicGroupsPeerAndExactSourceWithoutLeakingTheSourceOrConflatingAHybrid() {
        val peer = magnet + "&tr=https%3A%2F%2Ftracker.example%2Fprivate-token"
        val xs = "magnet:?%78t=urn%3Abtmh%3A1220${hash.uppercase()}&xs=https%3A%2F%2Ffiles.example%2Fa.torrent"
        val first = entry("<link><![CDATA[$peer]]></link>")
        val second = entry("<guid><![CDATA[$xs]]></guid>")
        assertEquals(peer, first.magnet)
        assertEquals(xs, second.magnet)
        assertNull(first.infoHash)
        assertEquals("btmh:$hash", first.key)
        assertEquals(first.key, first.reviewKey("one"))
        assertEquals(first.key, second.reviewKey("two"))
        assertFalse(first.toString().contains("private-token"))
        assertNotEquals(first.key, entry("<link>${magnet.dropLast(1)}c</link>").reviewKey("one"))
        assertNotEquals(first.key, entry("<link>$magnet&amp;xt=urn:btih:${hash.take(40)}</link>").reviewKey("one"))
    }

    @Test fun unboundClaimOrConflictingTopicCannotSelectAnUnrelatedEnclosure() {
        for (extra in listOf("<infohash>${hash.take(40)}</infohash>", "<guid>${magnet.dropLast(1)}c</guid>",
                "<guid>$magnet&amp;xt=urn:btmh:1220$hash</guid>")) {
            val item = entry("<link>$magnet</link>$extra<enclosure url='https://other.example/b.torrent'/>")
            assertTrue(item.conflictingIdentity)
            assertFalse(item.addable)
            assertNull(item.magnetIdentity)
        }
    }

    @Test fun unsupportedSourcesAndLongGuidNeverBecomeShortenedMagnetsOrUrlFallbacks() {
        for (suffix in listOf("&so=1", "&xs=http://other.example/a.torrent", "&dn=" + "x".repeat(8192) + "&so=1")) {
            val item = entry("<guid><![CDATA[$magnet$suffix]]></guid><link>https://other.example/b.torrent</link>")
            assertFalse(item.addable)
        }
    }
}
