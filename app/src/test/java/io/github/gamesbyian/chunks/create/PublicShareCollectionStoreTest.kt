package io.github.gamesbyian.chunks.create

import java.io.ByteArrayInputStream
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicShareCollectionStoreTest {
    private val time = Instant.parse("2026-01-01T12:00:00Z")

    /** Model SharedPreferences' cache-changing commit(false), as well as a fresh process read. */
    private class Storage(initial: String? = null) : PublicShareCollectionStore.Storage {
        var durable = initial
        var cache = initial
        var commits = 0
        var fail = false
        var falseReadback = false
        override fun read(): String? = cache
        override fun commit(value: String): Boolean {
            commits++
            cache = value
            if (fail) return false
            durable = value
            if (falseReadback) cache = null
            return true
        }
    }

    private fun entry(n: Int, hybrid: Boolean = false): PublicShareManifest {
        val bytes = ("public fixture " + n).toByteArray()
        val request = TorrentMetainfoBuilder.Request("fixture.bin",
            listOf(TorrentMetainfoBuilder.Entry(listOf("fixture.bin"), bytes.size.toLong()) {
                ByteArrayInputStream(bytes)
            }), trackerTiers = listOf(listOf("https://tracker.example/announce?passkey=fixture-secret")),
            hybrid = hybrid)
        return PublicShareManifest.review(TorrentMetainfoBuilder.build(request), false,
            "Public " + n, "Description " + n, time.plusSeconds(n.toLong()))
    }

    private fun store(storage: Storage, owner: PublicShareCollectionStore.Authority =
        PublicShareCollectionStore.Authority()) = PublicShareCollectionStore(storage, owner)

    private fun ids(bytes: ByteArray): List<String> {
        val rows = JSONObject(bytes.toString(Charsets.UTF_8)).getJSONArray("entries")
        return List(rows.length()) { rows.getJSONObject(it).getString("id") }
    }

    @Test fun exactSelectionSurvivesFreshProcessAndDoesNotIncludeUnselectedEntries() {
        val disk = Storage()
        val first = store(disk)
        val a = entry(1)
        val b = entry(2, hybrid = true)
        val c = entry(3)
        for (item in listOf(a, b, c)) {
            assertEquals(PublicShareCollectionStore.Result.VERIFIED,
                first.addNew(requireNotNull(first.observe()), item) { true })
        }
        assertEquals(3, disk.commits)
        val cold = store(Storage(disk.durable))
        val snapshot = requireNotNull(cold.observe())
        assertEquals(listOf(a.shareId, b.shareId, c.shareId), snapshot.entries.map { it.shareId })
        assertNull(cold.reviewedBytes(snapshot, emptySet()))
        assertNull(cold.reviewedBytes(snapshot, setOf(a.shareId, "missing")))
        val selected = requireNotNull(cold.reviewedBytes(snapshot, setOf(c.shareId, b.shareId)))
        assertEquals(listOf(b.shareId, c.shareId), ids(selected))
        assertFalse(selected.toString(Charsets.UTF_8).contains("fixture-secret"))
        assertFalse(selected.toString(Charsets.UTF_8).contains("tracker.example"))
        val rows = JSONObject(selected.toString(Charsets.UTF_8)).getJSONArray("entries")
        assertEquals(b.magnet, rows.getJSONObject(0).getString("magnet"))
        assertEquals("Description 3", rows.getJSONObject(1).getString("description"))
        val atom = requireNotNull(cold.reviewedBytes(snapshot, setOf(b.shareId, c.shareId), PublicShareExportFormat.ATOM))
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(atom.inputStream())
        val atomRows = doc.getElementsByTagNameNS("http://www.w3.org/2005/Atom", "entry")
        assertEquals(2, atomRows.length)
        assertEquals(b.shareId, (atomRows.item(0) as org.w3c.dom.Element)
            .getElementsByTagNameNS("http://www.w3.org/2005/Atom", "id").item(0).textContent)
        assertFalse(atom.toString(Charsets.UTF_8).contains("fixture-secret"))
    }

    @Test fun exportChecksTheStoredRevisionEvenWhenTheObservationIsStillCurrent() {
        val disk = Storage()
        val store = store(disk)
        val item = entry(1)
        assertEquals(PublicShareCollectionStore.Result.VERIFIED,
            store.addNew(requireNotNull(store.observe()), item) { true })
        val snapshot = requireNotNull(store.observe())
        assertThrows(UnsupportedOperationException::class.java) {
            (snapshot.entries as MutableList<PublicShareManifest>).clear()
        }
        assertEquals(listOf(item.shareId), ids(requireNotNull(store.reviewedBytes(snapshot, setOf(item.shareId)))))

        disk.cache = JSONObject(requireNotNull(disk.durable))
            .put("revision", "00000000-0000-0000-0000-000000000001").toString()
        assertTrue(store.current(snapshot))
        assertNull(store.reviewedBytes(snapshot, setOf(item.shareId), PublicShareExportFormat.ATOM))
        assertFalse(store.current(snapshot))
        assertEquals(1, disk.commits)
    }

    @Test fun reviewedAtomReusesItsExactBytesAndRefusesAChangedSavedRevision() {
        val disk = Storage()
        val store = store(disk)
        val item = entry(2, hybrid = true)
        assertEquals(PublicShareCollectionStore.Result.VERIFIED,
            store.addNew(requireNotNull(store.observe()), item) { true })
        val snapshot = requireNotNull(store.observe())
        val revision = requireNotNull(AtomDelivery.ReviewedRevision.select(store, snapshot, setOf(item.shareId)))
        val first = requireNotNull(revision.currentPayload())
        assertSame(first, revision.currentPayload())
        assertArrayEquals(item.bytes(PublicShareExportFormat.ATOM), first.bytes)
        assertEquals("chunks-${first.digest}.atom", revision.name)
        disk.cache = null
        assertTrue(revision.current())
        assertNull(revision.currentPayload())
        assertFalse(revision.current())
    }

    @Test fun staleEditorsCannotReplaceRemoveOrExportAndRevisionPreservesIdentityAndBystanders() {
        val disk = Storage()
        val owner = PublicShareCollectionStore.Authority()
        val aStore = store(disk, owner)
        val bStore = store(disk, owner)
        val a = entry(1)
        val b = entry(2)
        val empty = requireNotNull(aStore.observe())
        assertEquals(PublicShareCollectionStore.Result.REFUSED, aStore.addNew(empty, a) { false })
        assertEquals(0, disk.commits)
        assertEquals(PublicShareCollectionStore.Result.VERIFIED, aStore.addNew(empty, a) { true })
        assertEquals(PublicShareCollectionStore.Result.CONFLICT, bStore.addNew(empty, b) { true })
        val one = requireNotNull(bStore.observe())
        assertEquals(PublicShareCollectionStore.Result.DUPLICATE, bStore.addNew(one, a) { true })
        assertEquals(PublicShareCollectionStore.Result.VERIFIED, bStore.addNew(one, b) { true })
        val two = requireNotNull(aStore.observe())
        val changed = a.revise("Revised", "New description", time.plusSeconds(30))
        assertEquals(PublicShareCollectionStore.Result.REFUSED,
            aStore.revise(two, a.shareId, b) { true })
        assertEquals(PublicShareCollectionStore.Result.VERIFIED,
            aStore.revise(two, a.shareId, changed) { true })
        assertFalse(bStore.current(two))
        assertNull(bStore.reviewedBytes(two, setOf(a.shareId, b.shareId)))
        assertNull(bStore.reviewedBytes(two, setOf(a.shareId, b.shareId), PublicShareExportFormat.ATOM))
        assertEquals(PublicShareCollectionStore.Result.CONFLICT, bStore.remove(two, b.shareId) { true })
        val three = requireNotNull(bStore.observe())
        assertEquals(listOf(a.shareId, b.shareId), three.entries.map { it.shareId })
        assertEquals("Revised", three.entries.first().title)
        assertEquals(a.magnet, three.entries.first().magnet)
        assertTrue(three.entries.last().bytes().contentEquals(b.bytes()))
        assertEquals(PublicShareCollectionStore.Result.VERIFIED, bStore.remove(three, a.shareId) { true })
        assertNull(aStore.reviewedBytes(three, setOf(a.shareId)))
        val remaining = requireNotNull(store(Storage(disk.durable)).observe())
        assertEquals(listOf(b.shareId), remaining.entries.map { it.shareId })
        assertTrue(remaining.entries.single().bytes().contentEquals(b.bytes()))
        assertEquals(4, disk.commits)
    }

    @Test fun uncertainCommitInvalidatesEveryOldTicketAndCannotBeRetriedFromCache() {
        val disk = Storage()
        val owner = PublicShareCollectionStore.Authority()
        val first = store(disk, owner)
        val second = store(disk, owner)
        val a = entry(1)
        assertEquals(PublicShareCollectionStore.Result.VERIFIED,
            first.addNew(requireNotNull(first.observe()), a) { true })
        val old = requireNotNull(second.observe())
        val durableBefore = disk.durable
        disk.fail = true
        assertEquals(PublicShareCollectionStore.Result.UNVERIFIED,
            first.revise(old, a.shareId, a.revise("Tentative", "", time.plusSeconds(10))) { true })
        assertTrue(disk.cache != durableBefore)
        assertEquals(durableBefore, disk.durable)
        assertFalse(second.current(old))
        assertNull(second.observe())
        assertNull(second.reviewedBytes(old, setOf(a.shareId)))
        disk.fail = false
        assertEquals(PublicShareCollectionStore.Result.UNVERIFIED, second.remove(old, a.shareId) { true })
        assertEquals(2, disk.commits)
        val afterRestart = requireNotNull(store(Storage(disk.durable)).observe())
        assertEquals(a.title, afterRestart.entries.single().title)
    }

    @Test fun committedButUnverifiedReadbackAlsoFencesTheProcess() {
        val disk = Storage()
        val owner = PublicShareCollectionStore.Authority()
        val first = store(disk, owner)
        val before = requireNotNull(first.observe())
        disk.falseReadback = true
        val a = entry(4)
        assertEquals(PublicShareCollectionStore.Result.UNVERIFIED, first.addNew(before, a) { true })
        assertNull(store(disk, owner).observe())
        assertFalse(first.current(before))
        assertNull(first.reviewedBytes(before, setOf(a.shareId)))
        val fresh = requireNotNull(store(Storage(disk.durable)).observe())
        assertEquals(a.shareId, fresh.entries.single().shareId)
        assertEquals(1, disk.commits)
    }

    @Test fun postStagingReviewReopensTheExactRecordWithoutAnEditThroughTheStore() {
        val disk = Storage()
        val store = store(disk)
        val a = entry(3)
        assertEquals(PublicShareCollectionStore.Result.VERIFIED,
            store.addNew(requireNotNull(store.observe()), a) { true })
        val review = requireNotNull(store.observe())
        assertNotNull(store.reviewedBytes(review, setOf(a.shareId)))
        assertTrue(store.reviewStillCurrent(review))
        disk.cache = null
        assertTrue(store.current(review))
        assertFalse(store.reviewStillCurrent(review))
        assertFalse(store.current(review))
    }

    @Test fun invalidStoredRecordsAreNeverInterpretedAsEmptyOrPartiallyExportable() {
        val disk = Storage()
        val store = store(disk)
        val a = entry(5)
        assertEquals(PublicShareCollectionStore.Result.VERIFIED,
            store.addNew(requireNotNull(store.observe()), a) { true })
        val old = requireNotNull(store.observe())
        val valid = requireNotNull(disk.durable)
        val invalid = listOf(
            JSONObject(valid).put("schema", 2).toString(),
            JSONObject(valid).apply {
                getJSONObject("manifest").getJSONArray("entries").getJSONObject(0)
                    .put("magnet", a.magnet + "&tr=https://tracker.example/announce")
            }.toString(),
            JSONObject(valid).apply {
                getJSONObject("manifest").getJSONArray("entries").getJSONObject(0)
                    .put("visibility", "private")
            }.toString(),
            JSONObject(valid).apply {
                val entries = getJSONObject("manifest").getJSONArray("entries")
                entries.put(entries.getJSONObject(0))
            }.toString(),
            "{broken"
        )
        invalid.forEach { raw ->
            disk.cache = raw
            assertNull(store.observe())
            assertNull(store.reviewedBytes(old, setOf(a.shareId)))
            assertEquals(PublicShareCollectionStore.Result.CONFLICT, store.addNew(old, entry(6)) { true })
            assertEquals(raw, disk.cache)
        }
        assertEquals(1, disk.commits)
        disk.cache = valid
        assertNotNull(store.observe())
    }

    @Test fun collectionBoundRefusesOverflowWithoutEviction() {
        val disk = Storage()
        val store = store(disk)
        val items = (1..PublicShareManifest.MAX_ENTRIES).map { entry(it) }
        items.forEach { item ->
            assertEquals(PublicShareCollectionStore.Result.VERIFIED,
                store.addNew(requireNotNull(store.observe()), item) { true })
        }
        val full = requireNotNull(store.observe())
        assertEquals(PublicShareCollectionStore.Result.FULL,
            store.addNew(full, entry(1000)) { true })
        assertEquals(items.map { it.shareId }, requireNotNull(store.observe()).entries.map { it.shareId })
        assertEquals(PublicShareManifest.MAX_ENTRIES, disk.commits)
    }
}
