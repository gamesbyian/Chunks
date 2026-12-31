package io.github.gamesbyian.chunks.engine

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F04.12: strict blocklist parsing; an accidental broad or garbage list is refused whole. */
class LocalPeerBlocklistParseTest {
    private fun parse(text: String) = LocalPeerBlocklist.parse(text.byteInputStream())
    private fun ready(text: String) = parse(text) as LocalPeerBlocklist.Parse.Ready
    private fun v4(s: String) = LocalPeerBlocklist.parseV4(s)!!

    @Test fun readsP2pDatCidrAndSingleEntriesAndMergesThem() {
        val r = ready("""
            # comment
            // another comment
            Some Org, Inc: with colons:1.2.3.0-1.2.3.255
            001.002.004.000 - 001.002.004.255 , 000 , DAT entry
            009.009.009.000 - 009.009.009.255 , 200 , allowed, blocks nothing
            5.6.7.0/24
            8.8.4.4
            1.2.3.128-1.2.4.10
            2001:db8::/48
        """.trimIndent())
        val list = r.list
        assertEquals("1.2.3.0-1.2.4.255 merged, 5.6.7.0/24, 8.8.4.4, one IPv6", 4, list.rangeCount)
        assertArrayEquals(longArrayOf(v4("1.2.3.0"), v4("1.2.4.255"), v4("5.6.7.0"), v4("5.6.7.255"),
            v4("8.8.4.4"), v4("8.8.4.4")), list.v4)
        assertEquals(1, r.allowEntries)
        assertEquals(0, r.skipped)
        assertEquals(512L + 256 + 1, list.v4Addresses)
        assertFalse(list.coversPrivate)
        assertEquals(1, list.v6.size)
    }

    @Test fun gzipIsRecognisedByItsMagicBytes() {
        val bytes = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write("x:10.0.0.1-10.0.0.9\n".toByteArray()) } }
        val r = LocalPeerBlocklist.parse(bytes.toByteArray().inputStream()) as LocalPeerBlocklist.Parse.Ready
        assertEquals(1, r.list.rangeCount)
        assertTrue("10/8 is private", r.list.coversPrivate)
    }

    @Test fun bulkReadsKeepLinesAcrossChunksAndRestoredIpv6RangeLookups() {
        val prefix = ("#" + "comment".repeat(200) + "\r\n").repeat(20)
        val list = ready(prefix + "2001:db8:500::/48\r\n2001:db8:100::/48\n2001:db8:900::/48").list
        val bytes = ByteArrayOutputStream().also(list::write).toByteArray()
        val restored = requireNotNull(LocalPeerBlocklist.read(bytes.inputStream()))
        assertEquals(3, restored.rangeCount)
        assertTrue(restored.covers("2001:db8:100::1"))
        assertTrue(restored.covers("2001:db8:500::1"))
        assertTrue(restored.covers("2001:db8:900::1"))
        assertFalse(restored.covers("2001:db8:700::1"))
    }

    @Test fun broadOrMalformedListsAreRefusedWhole() {
        for (bad in listOf("everything:0.0.0.0-255.255.255.255", "0.0.0.0/0", "1.0.0.0/7", "::/0", "2001::/16",
                "a:1.2.3.9-1.2.3.1")) {
            assertTrue(bad, parse(bad) is LocalPeerBlocklist.Parse.Refused)
        }
        assertTrue("a /8 is the widest accepted", parse("10.0.0.0/8") is LocalPeerBlocklist.Parse.Ready)
        assertTrue("a page of HTML is not a blocklist",
            parse("<html>\n<body>\nnot a list\n1.2.3.4\n</body>\n</html>") is LocalPeerBlocklist.Parse.Refused)
        assertTrue("an empty list blocks nothing", parse("# nothing\n") is LocalPeerBlocklist.Parse.Refused)
        assertTrue("names are never resolved", parse("example.org") is LocalPeerBlocklist.Parse.Refused)
        assertTrue("octets over 255", parse("1.2.3.256") is LocalPeerBlocklist.Parse.Refused)
    }

    @Test fun theStoredFormRoundTripsAndRejectsDamage() {
        val list = ready("a:1.2.3.0-1.2.3.255\n2001:db8::1\n").list
        val bytes = ByteArrayOutputStream().also(list::write).toByteArray()
        val back = LocalPeerBlocklist.read(bytes.inputStream())!!
        assertArrayEquals(list.v4, back.v4)
        assertArrayEquals(list.v6.single().first, back.v6.single().first)
        assertEquals(null, LocalPeerBlocklist.read(bytes.copyOf(bytes.size - 1).inputStream()))
        assertEquals(null, LocalPeerBlocklist.read((bytes + byteArrayOf(0)).inputStream()))
    }
}
