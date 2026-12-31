package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.LocalChecksumComparison.Algorithm
import io.github.gamesbyian.chunks.LocalChecksumComparison.State
import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal.Pending
import org.junit.Assert.*
import org.junit.Test

class DeliveryChecksumsTest {
    private val row = Pending("id", "source", "place", "example.bin", 5, "a".repeat(64), "validator")
    @Test fun mappedAndWebDavChecksAgreeByExactLocalPathsDespiteGeneratedObjectNames() {
        val receipts = listOf(row, row.copy(source = "other", name = "copy-2.bin", digest = "b".repeat(64)))
        val plan = receipts.map { DeliveryFolderCheck.Plan(DeliveryFolderCheck.Member(it.source, it.size), it, null) }
        val checked = List(2) { DeliveryFolderCheck.Result("Match", DeliveryFolderCheck.Status.MATCH) }
        val paths = mapOf("other" to "Winter/雪.txt", "source" to "Winter/first file.txt")
        val local = requireNotNull(checkedLocalPaths(plan, checked, paths))
        val copied = requireNotNull(PayloadChecksums.export(local))
        assertFalse(copied.contains("copy-2.bin"))
        val mapped = receipts.reversed().map { saved ->
            MappingCheck.Found(paths.getValue(saved.source), MappedTree.Node(saved.id, saved.name, false,
                saved.size, "content://fixture/item", null), saved.digest)
        }
        assertEquals(copied, MappedChecksums.export(mapped.reversed()))
        assertTrue(MappedChecksums.compare(mapped, copied).single().contains("2 of 2"))
        assertNull(checkedLocalPaths(plan, checked.dropLast(1), paths))
        assertNull(checkedLocalPaths(plan, checked, paths - "other"))
        assertNull(checkedLocalPaths(plan, checked, paths + ("other" to paths.getValue("source"))))
        assertNull(checkedLocalPaths(plan, checked, paths + ("other" to "../outside")))
    }

    @Test fun folderRequiresAllShownFilesToMatchTheirOwnReceiptsInOnePlace() {
        val plan = (1..32).map {
            val saved = row.copy(source = "source$it", name = "file$it")
            DeliveryFolderCheck.Plan(DeliveryFolderCheck.Member(saved.source, saved.size), saved, null)
        }
        val ok = List(32) { DeliveryFolderCheck.Result("Verified", DeliveryFolderCheck.Status.MATCH) }
        assertEquals(plan.map { it.receipt }, matchedFolderReceipts(plan, ok))
        val longRows = requireNotNull(matchedFolderReceipts(plan, ok)).map { it.copy(name = "x".repeat(120) + it.name) }
        val text = longRows.reversed().joinToString("\r\n") { "${it.digest}  ${it.name}" }
        assertTrue(text.length > 4096)
        assertEquals(32, compareManifest(longRows, text, 8192, "these files").count { it.startsWith("Matches") })
        assertNull(matchedFolderReceipts(plan, ok.drop(1)))
        assertNull(matchedFolderReceipts(plan, ok.drop(1) + DeliveryFolderCheck.Result("Changed")))
        val first = requireNotNull(plan.first().receipt)
        for (bad in listOf(null, first.copy(source = "other"), first.copy(name = "file2"),
            first.copy(size = 4), first.copy(place = "other"), first.copy(name = "../file"))) {
            assertNull(matchedFolderReceipts(listOf(plan.first().copy(receipt = bad)) + plan.drop(1), ok))
        }
        assertNull(deliveryManifest(plan.take(2).map { requireNotNull(it.receipt) }))
    }

    @Test fun roundTripOnlyNamesAndDigestsThroughManifestReader() {
        val rows = listOf(row, row.copy(name = "other.bin"))
        val text = requireNotNull(deliveryManifest(rows))
        assertEquals(rows.joinToString("\n", postfix = "\n") { "${it.digest}  ${it.name}" }, text)
        val parsed = LocalChecksumManifest.review(text.byteInputStream(), Algorithm.SHA256, emptyList())
            as LocalChecksumManifest.ReviewResult.Ready
        assertEquals(rows.map { it.name }, parsed.plan.entries.map { it.row.path })
        val first = text.lineSequence().first()
        assertEquals(State.MATCHES, LocalChecksumComparison.compare(Algorithm.SHA256, row.digest, first, row.name))
        assertEquals(State.WRONG_FILE, LocalChecksumComparison.compare(Algorithm.SHA256, row.digest, first, "other.bin"))
    }

    @Test fun selectedDocumentRequiresExactLengthCompleteReadAndCurrentGrant() {
        val data = ByteArray(65539) { it.toByte() }
        val digest = io.github.gamesbyian.chunks.storage.sha256(data)
        fun read(size: Long) = deliveryDocumentDigest(data.inputStream(), size) { true }
        assertEquals(digest, read(data.size.toLong()))
        assertNull(read(data.size - 1L))
        assertNull(read(data.size + 1L))
        assertNull(read(0))
        var calls = 0
        assertNull(deliveryDocumentDigest(data.inputStream(), data.size.toLong()) { ++calls == 1 })
        val report = LocalWebDavDelivery.comparisonLine(row.copy(digest = digest),
            io.github.gamesbyian.chunks.storage.WebDavDelivery.Readback.DENIED, row.digest, digest)
        assertTrue(report.contains("document matches"))
        assertTrue(report.contains("Local bytes differ"))
        assertTrue(report.contains("refused access"))
    }

    @Test fun refusesMixedScopesDuplicateNamesAndInjectedRows() {
        val other = row.copy(name = "another")
        for (bad in listOf(row, other.copy(source = "different"), other.copy(place = "different"),
            other.copy(name = "../wrong"), other.copy(name = "bad\nextra"), other.copy(digest = "x"))) {
            assertNull(deliveryManifest(listOf(row, bad)))
        }
    }

    @Test fun pastedManifestJoinsExactNamesAndRejectsPartialOrAmbiguousInput() {
        val rows = listOf(row, row.copy(name = "other.bin"), row.copy(name = "absent"))
        val same = "${row.digest.uppercase()} *example.bin"
        val different = "${"b".repeat(64)}  other.bin"
        val nested = "${row.digest}  folder/absent"
        fun report(text: String) = compareManifest(rows, text, LocalChecksumComparison.MAX_INPUT, "this page")
        assertEquals(listOf("Names outside this page · 1", "Matches saved checksum · example.bin",
            "Differs from saved checksum · other.bin", "No supplied checksum · absent"),
            report("\uFEFF$different\r\n$nested\r\n$same\r\n"))
        for (bad in listOf(same, "bad", "${row.digest}  ../other.bin", " ".repeat(4096))) {
            assertFalse(report("$same\n$bad").single().contains("Matches"))
        }
        assertEquals(3, report(row.digest).count { it.startsWith("Matches") })
        assertEquals(3, report(requireNotNull(deliveryManifest(rows))).count { it.startsWith("Matches") })
    }
}
