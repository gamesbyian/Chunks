package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.DeliveryFolderCheck
import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal
import io.github.gamesbyian.chunks.LocalWebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavDelivery.Readback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WebDavReceiptJournalTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun pendingRecoveryKeepsMismatchesAndStopsOnDenialOrRevokedAuthority() {
        val root = temp.newFolder().toPath()
        val journal = LocalWebDavReceiptJournal(root)
        val place = "a".repeat(64)
        val digest = "c".repeat(64)
        val members = (1..4).map { index ->
            val scope = index.toString().repeat(64)
            val intent = LocalWebDavReceiptJournal.Intent(scope, place, "clip-$index.bin", 1, digest)
            requireNotNull(journal.tryBegin(index.toString().repeat(32), intent)).close()
            DeliveryFolderCheck.Member(scope, 1)
        }
        val checker = DeliveryFolderCheck(journal, place)
        val plan = checker.plan(members)
        val requests = mutableListOf<String>()
        val results = requireNotNull(checker.recover(plan, { true },
            { if (it == members[0]) "d".repeat(64) else digest }) {
            requests += it.name
            if (it.name == "clip-2.bin") Readback.DIGEST else Readback.DENIED
        })
        assertEquals(listOf("clip-2.bin", "clip-3.bin"), requests)
        assertTrue(results.all { it.recovered == null })
        assertTrue(checker.unchanged(plan))
        var allowed = true
        assertNull(checker.recover(plan, { allowed }, { digest }) {
            allowed = false
            Readback.MATCH
        })
        assertTrue(checker.unchanged(plan))
        allowed = true
        assertNull(checker.recover(plan, { allowed }, { digest }) {
            if (it.name == "clip-2.bin") allowed = false
            Readback.MATCH
        })
        val reopened = DeliveryFolderCheck(LocalWebDavReceiptJournal(root), place)
        assertEquals(listOf(false, true, true, true), reopened.plan(members).map { it.pending != null })
        assertNull(reopened.recover(plan, { true }, { error("Local") }) { error("Remote") })
        val mixed = reopened.plan(members)
        requests.clear()
        val denied = requireNotNull(reopened.recoverSelection(mixed, true, { true }, { digest }) {
            requests += it.name
            Readback.DENIED
        })
        assertEquals(listOf("clip-1.bin"), requests)
        assertTrue(denied.none { it.matched })
        assertEquals(mixed, reopened.afterRecovery(mixed, denied))
        val savedOnly = requireNotNull(reopened.recover(mixed, { true }, { digest }) {
            check(it.name != "clip-1.bin")
            Readback.MATCH
        })
        assertEquals(listOf(false, true, true, true), savedOnly.map { it.matched })
        assertNull(reopened.afterRecovery(mixed, denied))
    }

    @Test fun folderChecksUniqueReceiptsOnlyAndHoldsPendingOrAmbiguousFiles() {
        val journal = LocalWebDavReceiptJournal(temp.newFolder().toPath())
        val place = "a".repeat(64)
        val digest = "c".repeat(64)
        val members = (1..5).map { DeliveryFolderCheck.Member(it.toString().repeat(64), 1) }
        fun add(index: Int, id: Int, confirm: Boolean = true) {
            val scope = members[index].scope
            val intent = LocalWebDavReceiptJournal.Intent(scope, place, "clip-$id.bin", 1, digest)
            requireNotNull(journal.tryBegin(id.toString().repeat(32), intent)).use { }
            if (confirm) assertTrue(journal.confirm(requireNotNull(journal.findPending(scope, place))))
        }
        add(0, 1)
        add(1, 2)
        add(2, 3)
        add(2, 4)
        add(3, 5, false)
        val checker = DeliveryFolderCheck(journal, place)
        val page = checker.plan(members)
        assertEquals(2, page.count { it.receipt != null })
        assertTrue(page[2].reason!!.contains("Several"))
        assertTrue(page[3].reason!!.contains("Pending"))
        assertTrue(page[4].reason!!.contains("No verified"))
        val first = requireNotNull(page[0].receipt)
        assertTrue(journal.isVerifiedWithoutPending(first, members[0].scope, place))
        assertTrue(journal.hasDelivery(members[3].scope, place))
        assertFalse(journal.hasDelivery(members[4].scope, place))
        val reads = mutableListOf<String>()
        val checked = requireNotNull(checker.compare(page, { true },
            { if (it == members[1]) "d".repeat(64) else digest }) {
            reads += it.name
            Readback.MATCH
        })
        assertEquals(listOf("clip-1.bin"), reads)
        assertEquals(listOf(true, false, false, false, false), checked.map { it.matched })
        val summary = io.github.gamesbyian.chunks.folderReviewSummary(page, checked)
        assertTrue(summary.contains("1 of 5 matched"))
        assertTrue(summary.contains("Byte conflicts · 1 · Unable to verify · 0 · Skipped · 3"))
        val changed = requireNotNull(checker.compare(page, { true }, { digest }) {
            if (it.name == "clip-1.bin") Readback.DIGEST else Readback.VERSION
        })
        assertEquals(DeliveryFolderCheck.Status.CONFLICT, changed[0].status)
        assertEquals(DeliveryFolderCheck.Status.UNVERIFIED, changed[1].status)
        val refused = requireNotNull(checker.compare(page, { true }, { digest }) {
            reads += it.name
            Readback.DENIED
        })
        assertEquals(Readback.NOT_CHECKED.description, refused[1].message)
        assertTrue(io.github.gamesbyian.chunks.folderReviewSummary(page, refused)
            .contains("Byte conflicts · 0 · Unable to verify · 1 · Skipped · 4"))
        assertEquals(2, reads.size)
        assertNull(checker.compare(page, { false }, { error("Local") }) { error("Remote") })
        assertNull(DeliveryFolderCheck(journal, "d".repeat(64)).compare(page, { true }, { error("Local") }) { error("Remote") })
        val multiple = page[2]
        val picked = multiple.choose(multiple.choices.last())
        assertTrue(checker.unchanged(listOf(picked)))
        assertFalse(checker.unchanged(listOf(picked.copy(receipt = page[0].receipt))))
        assertFalse(checker.unchanged(listOf(picked.copy(choices = emptyList()))))
        add(2, 7)
        assertNull(checker.compare(listOf(picked), { true }, { error("Local") }) { error("Remote") })
        add(0, 6, false)
        val mixed = journal.review(members[0].scope, place)
        assertEquals("clip-6.bin", mixed.pending?.name)
        assertEquals(listOf(first), mixed.verified)
        assertFalse(journal.isVerifiedWithoutPending(first, members[0].scope, place))
        assertNull(checker.compare(page, { true }, { error("Local") }) { error("Remote") })
    }

    @Test fun wholeFolderChecksAllThirtyTwoAndStopsAcrossPageBoundaries() {
        val journal = LocalWebDavReceiptJournal(temp.newFolder().toPath())
        val place = "a".repeat(64)
        val digest = "b".repeat(64)
        val members = (1..32).map { n ->
            val scope = n.toString().padStart(64, '0')
            val intent = LocalWebDavReceiptJournal.Intent(scope, place, "member-$n", n.toLong(), digest)
            requireNotNull(journal.tryBegin(n.toString().padStart(32, '0'), intent)).use { }
            assertTrue(journal.confirm(requireNotNull(journal.findPending(scope, place))))
            DeliveryFolderCheck.Member(scope, n.toLong())
        }
        val folder = DeliveryFolderCheck(journal, place)
        val plan = folder.plan(members)
        assertEquals(528L, plan.sumOf { it.receipt!!.size })
        val reads = mutableListOf<String>()
        val result = folder.compare(plan, { true }, { digest }) { reads += it.source; Readback.MATCH }
        assertEquals(32, result!!.count { it.matched })
        assertEquals(members.map { it.scope }, reads)
        reads.clear()
        assertNull(folder.compare(plan, { reads.size < 6 }, { digest }) { reads += it.source; Readback.MATCH })
        assertEquals(6, reads.size)
        assertTrue(runCatching { folder.plan(members + DeliveryFolderCheck.Member("c".repeat(64), 1)) }.isFailure)
    }

    @Test fun pageReadsOnlyExactConfirmedReceiptsAndStopsOnRevocationOrRefusal() {
        val directory = temp.newFolder().toPath()
        val journal = LocalWebDavReceiptJournal(directory)
        val source = "a".repeat(64)
        val place = "b".repeat(64)
        for (n in 1..3) {
            val intent = LocalWebDavReceiptJournal.Intent(source, place, "clip-$n.bin", 1, "c".repeat(64))
            requireNotNull(journal.tryBegin(n.toString().repeat(32), intent)).use { }
            assertTrue(journal.confirm(requireNotNull(journal.findPending(source, place))))
        }
        val page = LocalWebDavReceiptJournal(directory).verified(source, place)
        assertEquals(3, page.size)
        val calls = mutableListOf<String>()
        val checked = journal.compare(source, place, page, { true }) {
            calls += it.name
            if (calls.size == 1) Readback.MATCH else Readback.DENIED
        }
        assertEquals(listOf(Readback.MATCH, Readback.DENIED, Readback.NOT_CHECKED), checked)
        assertEquals(page.take(2).map { it.name }, calls)
        val report = page.zip(requireNotNull(checked)).map { (row, result) ->
            LocalWebDavDelivery.comparisonLine(row, result, row.digest)
        }
        assertEquals("${page[0].name} · Local bytes match receipt · WebDAV · Verified against receipt", report.first())
        assertTrue(report[1].endsWith(Readback.DENIED.description))
        assertTrue(report[2].endsWith(Readback.NOT_CHECKED.description))
        val changed = LocalWebDavDelivery.comparisonLine(page.first(), Readback.MATCH, "0".repeat(64))
        assertTrue(changed.contains("Local bytes differ from receipt"))
        assertTrue(changed.endsWith(Readback.MATCH.description))
        val interrupted = journal.compare(source, place, page, { true }) {
            if (it == page[1]) throw java.io.IOException("lost read")
            require(it == page.first())
            Readback.MATCH
        }
        assertEquals(listOf(Readback.MATCH, Readback.UNKNOWN, Readback.NOT_CHECKED), interrupted)
        assertNull(journal.compare(source, place, page + page.first(), { true }) { error("duplicate") })
        assertNull(journal.compare(source, place, page + page.first().copy(id = "d".repeat(32)), { true }) { error("extra") })
        assertNull(journal.compare(source, place, listOf(page.first().copy(name = "other")), { true }) { error("changed") })
        assertNull(journal.compare(source, "f".repeat(64), page, { true }) { error("other place") })
        var current = true
        assertNull(journal.compare(source, place, page, { current }) {
            assertTrue(current)
            current = false
            Readback.MATCH
        })
        assertEquals(page, journal.verified(source, place))
    }

    @Test fun capacityReservesAnObservationEvenForALegacyLastSlotIntent() {
        val directory = temp.newFolder().toPath()
        val journal = LocalWebDavReceiptJournal(directory)
        val source = "a".repeat(64)
        val place = "b".repeat(64)
        val intent = LocalWebDavReceiptJournal.Intent(source, place, "clip.bin", 1, "c".repeat(64))
        fun id(index: Int) = index.toString(16).padStart(32, '0')
        val sample = requireNotNull(journal.tryBegin(id(1), intent)).use {
            it.append(LocalWebDavReceiptJournal.NOT_SENT)
            it.path
        }
        for (n in 2..510) java.nio.file.Files.copy(sample, sample.resolveSibling(id(n) + ".log"))
        val last = requireNotNull(journal.tryBegin(id(511), intent)).use { it.path }
        val legacy = java.nio.file.Files.readAllBytes(last)
        val pending = requireNotNull(journal.findPending(source, place))
        assertTrue(journal.confirm(pending))
        assertEquals(listOf(pending), journal.verified(source, place))
        fun refused() {
            assertTrue(runCatching { journal.tryBegin(id(600), intent) }.exceptionOrNull() is LocalWebDavReceiptJournal.Full)
            assertTrue(java.nio.file.Files.notExists(sample.resolveSibling(id(600) + ".log")))
        }
        refused()
        // A pre-upgrade directory with 512 closed records and one unresolved intent.
        val old = temp.newFolder().toPath()
        val upgrade = LocalWebDavReceiptJournal(old)
        val first = requireNotNull(upgrade.tryBegin(id(1), intent)).use {
            it.append(LocalWebDavReceiptJournal.NOT_SENT)
            it.path
        }
        for (n in 2..511) java.nio.file.Files.copy(first, first.resolveSibling(id(n) + ".log"))
        assertTrue(runCatching { upgrade.tryBegin(id(600), intent) }.exceptionOrNull() is LocalWebDavReceiptJournal.Full)
        java.nio.file.Files.copy(first, first.resolveSibling(id(512) + ".log"))
        java.nio.file.Files.write(first.resolveSibling(id(513) + ".log"), legacy)
        val recovered = requireNotNull(upgrade.findPending(source, place))
        assertTrue(upgrade.confirm(recovered))
        assertEquals(listOf(recovered), LocalWebDavReceiptJournal(old).verified(source, place))
        assertNull(upgrade.findPending(source, place))
    }

    @Test fun unresolvedReceiptSurvivesReopenAndRequiresAnIndependentObservation() {
        val directory = temp.newFolder().toPath()
        val source = sha256("source".encodeToByteArray())
        val place = sha256("place".encodeToByteArray())
        val digest = sha256("fixture bytes".encodeToByteArray())
        val intent = LocalWebDavReceiptJournal.Intent(source, place, "fixture-copy.bin", 13, digest)
        val first = "a".repeat(32)
        val next = "b".repeat(32)
        LocalWebDavReceiptJournal(directory).tryBegin(first, intent)?.use { }
            ?: error("The first write intent was not persisted")
        val reopened = LocalWebDavReceiptJournal(directory)
        val pending = requireNotNull(reopened.findPending(source, place))
        assertEquals(first, pending.id)
        assertEquals(intent.name, pending.name)
        assertEquals(intent.size, pending.size)
        assertEquals(digest, pending.digest)
        assertNull(pending.etag)
        assertNull(reopened.tryBegin(next, intent))
        assertNull(reopened.findPending(source, sha256("other place".encodeToByteArray())))
        assertTrue(reopened.confirm(pending))
        assertEquals(listOf(pending), LocalWebDavReceiptJournal(directory).verified(source, place))
        assertTrue(reopened.verified(source, sha256("other".encodeToByteArray())).isEmpty())
        assertNull(LocalWebDavReceiptJournal(directory).findPending(source, place))
        requireNotNull(reopened.tryBegin(next, intent.copy(name = "other.bin"))).use {
            it.append(org.json.JSONObject().put("etag", "\"version\"").toString())
            it.append(LocalWebDavReceiptJournal.CONFIRMED)
        }
        requireNotNull(reopened.tryBegin("c".repeat(32), intent)).use { it.append(LocalWebDavReceiptJournal.NOT_SENT) }
        val history = LocalWebDavReceiptJournal(directory).verified(source, place)
        assertEquals(listOf(intent.name, "other.bin"), history.map { it.name })
        assertEquals("\"version\"", history.last().etag)
        assertNull(reopened.findPending(source, place))
    }
}
