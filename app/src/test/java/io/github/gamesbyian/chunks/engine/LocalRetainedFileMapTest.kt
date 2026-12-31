package io.github.gamesbyian.chunks.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalRetainedFileMapTest {
    private val native = "d4:abcdi1e4:infod4:name6:Seriese6:pieces3:xyz5:zzzzzli1ei2eee".toByteArray()
    private fun declared(vararg paths: String, padding: Int = -1) = paths.mapIndexed { i, p ->
        LocalEffectivePayloadRoster.DeclaredFile(p, i * 100L, 100L, padding = i == padding)
    }

    private val id0 = LocalBackingIdentity(66306, 1234567, 100)
    private val id2 = LocalBackingIdentity(66306, -9_000_000_000L, 0)
    private val prior = "d4:abcdi0ee".toByteArray()
    private fun pending(map: Map<Int, String>, ids: Map<Int, LocalBackingIdentity>) =
        LocalRetainedFileMap.Record(map, verified = false, identities = ids, prior = prior)
    private fun field(body: String) = "d22:chunks-effective-files${body}e".toByteArray()

    @Test fun returnedNamesRequireTheirOwnVersionAndEveryReviewedIdentity() {
        val map = mapOf(0 to "Series/a.bin")
        val declared = declared("Series/a.bin")
        val record = LocalRetainedFileMap.Record(map, false, mapOf(0 to id0), prior, setOf(0))
        for (value in listOf(record, record.promoted(), record.confirmed())) {
            val encoded = requireNotNull(LocalRetainedFileMap.embed(native, value))
            assertEquals(value, LocalRetainedFileMap.read(encoded))
            assertEquals(setOf(0), value.returned)
            assertTrue(value.nativeOverrides.isEmpty())
            assertNull(LocalRetainedFileMap.problem(value.map, declared, value.returned))
            assertNotNull(LocalRetainedFileMap.problem(value.map, declared))
            assertNotNull(LocalRetainedFileMap.problem(value.map, declared("Series/b.bin"), value.returned))
            val text = encoded.toString(Charsets.US_ASCII)
            assertTrue(text.contains("8:returnedli0ee1:vi3e"))
            for (bad in listOf("8:returnedli0ee1:vi2e", "1:vi3e", "8:returnedli1ee1:vi3e",
                "8:returnedli0ei0ee1:vi3e", "8:returnedle1:vi3e")) {
                assertNull(LocalRetainedFileMap.read(text.replace("8:returnedli0ee1:vi3e", bad).toByteArray()))
            }
        }
    }

    @Test fun replacingTheMapPreservesEveryNativeByte() {
        val record = pending(mapOf(2 to "Series/Ã©/x.bin", 0 to "other.bin"), mapOf(2 to id2, 0 to id0))
        val embedded = requireNotNull(LocalRetainedFileMap.embed(native, record))
        assertEquals(record, LocalRetainedFileMap.read(embedded))
        assertArrayEquals(prior, LocalRetainedFileMap.read(embedded)!!.prior)
        assertTrue(LocalRetainedFileMap.Fields(embedded).hasRetainedMap)
        // Inserted in sorted key position: after "abcd", before "info".
        assertTrue(String(embedded, Charsets.ISO_8859_1).startsWith("d4:abcdi1e22:chunks-effective-filesd3:ids"))
        assertNativeEntries(embedded)
        // Promotion keeps the prior and identities until the binding is confirmed again.
        val replaced = requireNotNull(LocalRetainedFileMap.embed(embedded, record.promoted()))
        val promoted = requireNotNull(LocalRetainedFileMap.read(replaced))
        assertEquals(record.promoted(), promoted)
        assertTrue(promoted.verified)
        assertArrayEquals(prior, promoted.prior)
        assertEquals(mapOf(2 to id2, 0 to id0), promoted.identities)
        assertNativeEntries(replaced)
        // Confirmation drops the prior and still keeps the identities.
        val confirmed = requireNotNull(LocalRetainedFileMap.read(
            requireNotNull(LocalRetainedFileMap.embed(replaced, record.confirmed()))))
        assertEquals(record.confirmed(), confirmed)
        assertTrue(confirmed.verified)
        assertNull(confirmed.prior)
        assertEquals(mapOf(2 to id2, 0 to id0), confirmed.identities)
        assertTrue(confirmed != promoted)
    }

    private fun assertNativeEntries(snapshot: ByteArray) {
        val prefix = "d4:abcdi1e"
        val suffix = "4:infod4:name6:Seriese6:pieces3:xyz5:zzzzzli1ei2eee"
        assertArrayEquals(native, snapshot.copyOfRange(0, prefix.length) +
            snapshot.copyOfRange(snapshot.size - suffix.length, snapshot.size))
    }

    @Test fun allExtensionsUseTheSameExactSnapshotAndReplaceOnlySuppliedValues() {
        val digest = ByteArray(32) { 0x61 }
        val order = "1234567890abcdef".repeat(2)
        val original = "d1:ai1e15:chunks-order-id32:${"0".repeat(32)}1:z3:abce".toByteArray()
        val amended = requireNotNull(LocalRetainedFileMap.amend(
            original, orderId = order, magnetWitness = digest, selectionNeedsReview = true
        ))
        val expected = "d1:ai1e21:chunks-magnet-request32:${"a".repeat(32)}" +
            "15:chunks-order-id32:${order}23:chunks-review-selectioni1e1:z3:abce"
        assertArrayEquals(expected.toByteArray(), amended)
        val fields = LocalRetainedFileMap.Fields(amended)
        assertEquals(order, fields.orderId())
        assertTrue(fields.matchesMagnetRequest(digest, false))
        assertFalse(fields.matchesMagnetRequest(ByteArray(32), false))
        assertTrue(fields.needsSelectionReview)
        assertNull(fields.heldSelection())
        assertFalse(fields.hasRetainedMap)
        assertArrayEquals(amended, LocalRetainedFileMap.amend(amended, orderId = order))
    }

    @Test fun binaryPriorIsCopiedExactlyBetweenCurrentFields() {
        val previous = byteArrayOf(0, 0x64, 0x65, 0xff.toByte(), 0)
        val record = LocalRetainedFileMap.Record(mapOf(0 to "a"), false,
            mapOf(0 to LocalBackingIdentity(1, 2, 3)), previous, setOf(0))
        val expected = "d22:chunks-effective-filesd3:idslli0ei1ei2ei3eee3:maplli0e1:aee5:prior5:".toByteArray() +
            previous + "8:returnedli0ee1:vi3e8:verifiedi0eee".toByteArray()
        val amended = requireNotNull(LocalRetainedFileMap.embed("de".toByteArray(), record))
        assertArrayEquals(expected, amended)
        assertArrayEquals(previous, LocalRetainedFileMap.read(amended)?.prior)
    }

    @Test fun aPendingRecordNeedsEveryIdentityAndItsPrior() {
        assertThrows(IllegalArgumentException::class.java) { pending(mapOf(0 to "a", 1 to "b"), mapOf(0 to id0)) }
        assertThrows(IllegalArgumentException::class.java) {
            LocalRetainedFileMap.Record(mapOf(0 to "a"), verified = false, identities = mapOf(0 to id0), prior = null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalRetainedFileMap.Record(mapOf(0 to "a"), verified = true, identities = mapOf(0 to id0), prior = ByteArray(0))
        }
        // A verified record may still be bound to its prior (promoted, not yet confirmed).
        assertNotNull(LocalRetainedFileMap.Record(mapOf(0 to "a"), verified = true, identities = mapOf(0 to id0), prior = prior))
    }

    @Test fun absentMalformedOrUnsupportedRecordsReadAsNothing() {
        assertNull(LocalRetainedFileMap.read(native))
        assertFalse(LocalRetainedFileMap.Fields(native).hasRetainedMap)
        val one = pending(mapOf(0 to "a"), mapOf(0 to id0))
        for (bad in listOf("", "le", "d3:abc", "d4:abcdi1e", "d4:abcdi1eex", "d1:ai1e1:ai2ee", "d1:a99:xe"))
            assertNull(bad, LocalRetainedFileMap.embed(bad.toByteArray(), one))
        val ids = "3:idslli0ei1ei2ei3eee"
        val valid = field("d${ids}3:maplli0e1:aee5:prior2:de1:vi2e8:verifiedi0ee")
        assertNotNull(LocalRetainedFileMap.read(valid))
        // Promoted but not yet confirmed: verified, still carrying the prior.
        val promoted = requireNotNull(LocalRetainedFileMap.read(field("d${ids}3:maplli0e1:aee5:prior2:de1:vi2e8:verifiedi1ee")))
        assertTrue(promoted.verified)
        assertArrayEquals("de".toByteArray(), promoted.prior)
        // The unshipped version 1 (no identities, no prior) is not admitted.
        val versionOne = field("d3:maplli0e1:aee1:vi1e8:verifiedi0ee")
        assertTrue(LocalRetainedFileMap.Fields(versionOne).hasRetainedMap)
        assertNull(LocalRetainedFileMap.read(versionOne))
        for (body in listOf(
            "d${ids}3:maplli0e1:aee5:prior2:de1:vi2e8:verifiedi0e1:zi0ee",           // extra field
            "d${ids}3:maplli0e1:aeli0e1:bee5:prior2:de1:vi2e8:verifiedi0ee",         // duplicate index
            "d${ids}3:maple5:prior2:de1:vi2e8:verifiedi0ee",                         // empty map
            "d3:idsle3:maplli0e1:aee5:prior2:de1:vi2e8:verifiedi0ee",                // missing identity
            "d${ids}3:maplli0e1:aee1:vi2e8:verifiedi0ee",                            // pending without prior
            "d${ids}3:maplli0e1:aee5:prior0:1:vi2e8:verifiedi0ee",                   // empty prior
            "d3:idslli0ei1ei2ei-3eee3:maplli0e1:aee5:prior2:de1:vi2e8:verifiedi0ee", // negative length
            "d3:maplli0e1:aee${ids}5:prior2:de1:vi2e8:verifiedi0ee"                  // unsorted
        )) assertNull(body, LocalRetainedFileMap.read(field(body)))
        val invalidUtf8 = byteArrayOf(*"d22:chunks-effective-filesd${ids}3:maplli0e1:".toByteArray(), 0xff.toByte(),
            *"ee5:prior2:de1:vi2e8:verifiedi0eee".toByteArray())
        assertNull(LocalRetainedFileMap.read(invalidUtf8))
        val deep = "d1:a" + "l".repeat(200) + "e".repeat(200) + "e"
        assertNull(LocalRetainedFileMap.embed(deep.toByteArray(), one))
    }

    @Test fun proposedMapsMustStayUnambiguousRelativeChildren() {
        val files = declared("Series/a.bin", "Series/b.bin", "Series/pad", padding = 2)
        assertNull(LocalRetainedFileMap.problem(mapOf(0 to "Series/renamed.bin"), files))
        assertNull(LocalRetainedFileMap.problem(mapOf(0 to "outside.bin", 1 to "Other/b.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(emptyMap(), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "Series/b.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "SERIES/B.BIN"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "x.bin", 1 to "x.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "../x.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "/abs/x.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "Series/a.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(2 to "pad.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(9 to "x.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "Series/b.bin/inner"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "Series"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "series/a2.bin"), files))
        assertNotNull(LocalRetainedFileMap.problem(mapOf(0 to "Series/x.bin", 1 to "x.bin"), files))
    }

    @Test fun nativeExportFormMatchesThePinnedDependency() {
        val files = declared("Series/a.bin", "Series/b.bin")
        assertEquals("Series", LocalRetainedFileMap.torrentFolder(files))
        assertNull(LocalRetainedFileMap.torrentFolder(declared("single.bin")))
        assertNull(LocalRetainedFileMap.torrentFolder(declared("A/a.bin", "B/b.bin")))
        // Recorded by LocalNativeFileMapExportContractTest against libtorrent4j 2.1.0-39.
        assertEquals(mapOf(0 to "renamed.bin", 1 to "Nested/r.bin", 2 to "outside.bin", 3 to "Elsewhere/r.bin"),
            LocalRetainedFileMap.nativeExportForm(mapOf(0 to "Series/renamed.bin", 1 to "Series/Nested/r.bin",
                2 to "outside.bin", 3 to "Elsewhere/r.bin"), "Series"))
        assertEquals(mapOf(0 to "x/y.bin"), LocalRetainedFileMap.nativeExportForm(mapOf(0 to "x/y.bin"), null))
    }
}
