package io.github.gamesbyian.chunks.engine

import android.database.sqlite.SQLiteDatabase
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Native SQLite with host filesystem calls, separate from Android runtime/power-loss acceptance. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29, 35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalResumeDatabaseTest {
    @get:Rule val temp = TemporaryFolder()
    private val hash = "a".repeat(40)
    private fun root() = temp.newFolder()
    private fun open(root: File) = LocalResumeDatabase.open(root,
        LocalResumeDirectoryInventory.prepare(root))
    private fun file(root: File) = File(File(root, LocalResumeDatabase.DIRECTORY), LocalResumeDatabase.DATABASE)
    private fun sql(root: File) = SQLiteDatabase.openDatabase(file(root).absolutePath, null,
        SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
    private fun refused(block: () -> Unit) {
        try { block(); fail("Expected persistence refusal") } catch (_: Exception) { }
    }

    @Test fun pendingIntentsRemainExplicitUntilARealFreshSessionCanReconcile() {
        val root = root()
        val retired = "a".repeat(40)
        val retained = "b".repeat(40)
        val corrupt = "c".repeat(40)
        open(root).use { store ->
            store.save(retired, "to remove".toByteArray())
            store.save(retained, "still active".toByteArray())
            store.removeIntent(retired)
        }
        open(root).use { reopened ->
            assertEquals(listOf(retired), reopened.pendingRemovals())
            assertFalse(reopened.canRegister(retired))
            assertArrayEquals("still active".toByteArray(), reopened.current(retained))
            // The persistence layer alone never decides that native I/O has ended.
            assertFalse(reopened.canRegister(retired))
            reopened.removeCommit(retired)
            assertTrue(reopened.canRegister(retired))
            assertEquals(emptyList<String>(), reopened.pendingRemovals())
            assertArrayEquals("still active".toByteArray(), reopened.current(retained))
        }
        open(root).use { reopened ->
            assertTrue(reopened.canRegister(retired))
            assertEquals(listOf(retained), reopened.restorableKeys())
        }
    }

    @Test fun repeatedSnapshotsAndRetireReAddReuseBoundedStorageAcrossReopen() {
        val root = root()
        val payload = ByteArray(64 * 1024) { (it % 251).toByte() }
        var afterWarmup = 0L
        var peakSavedBytes = 0L
        repeat(8) { cycle ->
            open(root).use { store ->
                assertTrue(store.canRegister(hash))
                repeat(64) { save ->
                    payload[0] = cycle.toByte(); payload[1] = save.toByte()
                    store.save(hash, payload)
                }
                peakSavedBytes = maxOf(peakSavedBytes, file(root).length())
                assertTrue("An active job's periodic saves must also stay bounded",
                    file(root).length() < 4L * payload.size)
            }
            open(root).use { restored ->
                assertArrayEquals(payload, restored.current(hash))
                assertEquals(listOf(hash), restored.restorableKeys())
                restored.removeIntent(hash)
            }
            open(root).use { interruptedRemove ->
                assertFalse(interruptedRemove.canRegister(hash))
                assertTrue(interruptedRemove.restorableKeys().isEmpty())
                refused { interruptedRemove.save(hash, payload) }
                interruptedRemove.removeCommit(hash)
            }
            val bytes = file(root).length()
            if (cycle == 1) afterWarmup = bytes
            if (cycle > 1) assertTrue("History must reuse SQLite pages: $afterWarmup -> $bytes",
                bytes <= afterWarmup + 16 * 1024)
        }
        assertTrue(file(root).length() < 4L * payload.size)
        assertEquals(setOf("format", "authority", LocalResumeDatabase.DATABASE),
            file(root).parentFile.listFiles()!!.map { it.name }.toSet())
        println("CHUNKS_RESUME_DATABASE saves=512 cycles=8 bytes_after_remove=${file(root).length()} " +
            "peak_saved_bytes=$peakSavedBytes payload_bytes=${payload.size}")
    }

    @Test fun supportedResumeLargerThanDefaultAndroidCursorWindowRestoresExactly() {
        val root = root()
        val payload = ByteArray(3 * 1024 * 1024) { (it % 251).toByte() }
        open(root).use { it.save(hash, payload) }
        open(root).use { assertArrayEquals(payload, it.current(hash)) }
    }

    @Test fun payloadReadsAreOwnedAndMustMatchTheOpenStoresVerifiedRecord() {
        val root = root()
        val payload = "durable".toByteArray()
        open(root).use { store ->
            store.save(hash, payload)
            checkNotNull(store.current(hash)).fill(0)
            assertArrayEquals(payload, store.current(hash))
            store.save(hash, payload)
            sql(root).use { database ->
                database.rawQuery("SELECT revision FROM resumes WHERE hash=?", arrayOf(hash)).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals(1L, cursor.getLong(0))
                }
                database.execSQL("UPDATE resumes SET payload=? WHERE hash=?",
                    arrayOf("changed".toByteArray(), hash))
            }
            refused { store.current(hash) }
            refused { store.removeIntent(hash) }
        }
        refused { open(root).close() }
    }

    @Test fun migrationPreservesLatestStateTombstonesAndTornHistoryRefusalWithoutDeletingInputs() {
        val root = root()
        val old = LocalResumeEventStore.open(root, emptyList())
        old.save(hash, "older".toByteArray())
        old.save(hash, "latest".toByteArray())
        val removed = "b".repeat(40)
        old.save(removed, "retired".toByteArray())
        old.removeIntent(removed); old.removeCommit(removed)
        val pending = "c".repeat(40)
        old.removeIntent(pending)
        val corrupt = "d".repeat(40)
        old.save(corrupt, "previous".toByteArray())
        File(root, "$corrupt.resume-event.000000000002").writeText("torn")
        val originals = root.listFiles()!!.associate { it.name to it.readBytes() }
        open(root).use { migrated ->
            assertArrayEquals("latest".toByteArray(), migrated.current(hash))
            assertTrue(migrated.canRegister(removed))
            assertFalse(migrated.canRegister(pending))
            assertFalse(migrated.canRegister(corrupt))
            assertEquals("Only an authentic durable intent may be cold-reconciled",
                listOf(pending), migrated.pendingRemovals())
            assertEquals(1, migrated.problems().size)
            assertEquals(hash, migrated.restorableKeys().single())
            migrated.save(removed, "new explicit Add".toByteArray())
        }
        for ((name, bytes) in originals) assertArrayEquals(name, bytes, File(root, name).readBytes())
        open(root).use { reopened ->
            assertArrayEquals("new explicit Add".toByteArray(), reopened.current(removed))
            assertFalse(reopened.canRegister(pending))
            assertEquals(1, reopened.problems().size)
        }
    }

    @Test fun failedTransactionRequiresReconciliationAndKeepsLastCommittedSnapshot() {
        val root = root()
        val store = open(root)
        store.save(hash, "durable".toByteArray())
        sql(root).use { database ->
            database.execSQL("CREATE TRIGGER fail_save AFTER INSERT ON resumes BEGIN SELECT RAISE(ABORT, 'injected interruption'); END")
        }
        refused { store.save(hash, "not committed".toByteArray()) }
        refused { store.current(hash) }
        store.close()
        sql(root).use { it.execSQL("DROP TRIGGER fail_save") }
        open(root).use { restored ->
            assertArrayEquals("durable".toByteArray(), restored.current(hash))
        }
    }

    private fun failWrites(root: File, phase: String = "SAVED") = sql(root).use {
        it.execSQL("CREATE TRIGGER fail_save BEFORE INSERT ON resumes WHEN NEW.phase='$phase' " +
            "BEGIN SELECT RAISE(ABORT, 'injected interruption'); END")
    }
    private fun allowWrites(root: File) = sql(root).use { it.execSQL("DROP TRIGGER fail_save") }

    @Test fun anInterruptedSaveIsReconciledInPlaceWithoutReplayingItOrTouchingOtherRecords() {
        val root = root()
        val other = "b".repeat(40)
        open(root).use { store ->
            var noticed = 0
            store.onUncertain { noticed++ }
            store.save(hash, "durable".toByteArray())
            store.save(other, "unrelated".toByteArray())
            assertTrue("Nothing to recover", store.recover())
            failWrites(root)
            refused { store.save(hash, "not committed".toByteArray()) }
            refused { store.save(other, "refused before it is tried".toByteArray()) }
            refused { store.removeIntent(other) }
            assertEquals("One incident", 1, noticed)
            assertTrue(store.uncertain)
            assertFalse("An unrecognised schema is never adopted", store.recover())
            refused { store.save(other, "still refused".toByteArray()) }
            allowWrites(root)
            assertTrue(store.recover())
            assertFalse(store.uncertain)
            assertArrayEquals("durable".toByteArray(), store.current(hash))
            assertArrayEquals("unrelated".toByteArray(), store.current(other))
            store.save(hash, "a new checkpoint".toByteArray())
            store.save(other, "another one".toByteArray())
            assertEquals(1, noticed)
        }
        open(root).use { restored ->
            assertArrayEquals("a new checkpoint".toByteArray(), restored.current(hash))
            assertArrayEquals("another one".toByteArray(), restored.current(other))
        }
    }

    @Test fun aFullVolumeIsRecoveredOnceSpaceReturns() {
        val root = root()
        open(root).use { store ->
            store.save(hash, "durable".toByteArray())
            val full = LocalResumeDatabase::class.java.getDeclaredField("database").apply { isAccessible = true }
            val connection = full.get(store) as SQLiteDatabase
            connection.rawQuery("PRAGMA max_page_count=1", null).use { it.moveToFirst() }
            refused { store.save(hash, ByteArray(512 * 1024) { 7 }) }
            assertTrue(store.uncertain)
            assertTrue(store.recover())
            assertArrayEquals("durable".toByteArray(), store.current(hash))
            store.save(hash, ByteArray(512 * 1024) { 9 })
            assertArrayEquals(ByteArray(512 * 1024) { 9 }, store.current(hash))
        }
    }

    /** The commit landed and only its answer was lost: the store must adopt it, not report or repeat it. */
    @Test fun anInterruptedRemoveThatReachedStorageCanBeRepeatedOrReplacedByTheLiveTransfer() {
        for (repeat in listOf(true, false)) {
            val root = root()
            open(root).use { store ->
                store.save(hash, "durable".toByteArray())
                failAfterCommit(store) { store.removeIntent(hash) }
                assertTrue(store.recover())
                assertNull(store.current(hash))
                assertEquals(listOf(hash), store.pendingRemovals())
                assertFalse(store.canRegister(hash))
                if (repeat) {
                    store.removeIntent(hash)
                    store.removeCommit(hash)
                } else {
                    store.save(hash, "live transfer".toByteArray())
                    store.removeIntent(hash)
                    refused { store.save(hash, "after a real intent".toByteArray()) }
                }
            }
            open(root).use {
                assertTrue(it.restorableKeys().isEmpty())
                assertEquals(repeat, it.canRegister(hash))
            }
        }
    }

    private fun failAfterCommit(store: LocalResumeDatabase, write: () -> Unit) {
        write()
        // What is left after a commit whose answer was lost: storage is one revision ahead of the last confirmation.
        val states = LocalResumeDatabase::class.java.getDeclaredField("states").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") val live = states.get(store) as MutableMap<String, Any>
        val after = live.getValue(hash)
        val copy = after.javaClass.declaredMethods.single { it.name == "copy" }.apply { isAccessible = true }
        val before = copy.invoke(after, hash, "SAVED", MessageDigest.getInstance("SHA-256")
            .digest("durable".toByteArray()).joinToString("") { "%02x".format(it) }, "$hash.resume-database", null, 1L, null)
        live[hash] = before
        LocalResumeDatabase::class.java.declaredMethods.single { it.name == "doubt" && it.parameterCount == 3 }
            .apply { isAccessible = true }.invoke(store, hash, before, after)
    }

    @Test fun damagedOrForeignRecordsAreNeverAdoptedByRecovery() {
        val root = root()
        val other = "b".repeat(40)
        open(root).use { store ->
            store.save(hash, "durable".toByteArray())
            store.save(other, "unrelated".toByteArray())
            failWrites(root)
            refused { store.save(hash, "not committed".toByteArray()) }
            allowWrites(root)
            // Someone else changed a record that has nothing to do with the failure.
            sql(root).use { it.execSQL("UPDATE resumes SET revision=9 WHERE hash='$other'") }
            assertFalse(store.recover())
            assertTrue(store.uncertain)
            refused { store.save(hash, "never".toByteArray()) }
            assertEquals("Who owns a record is still known", null, store.boundIdentity(other))
            sql(root).use { it.execSQL("UPDATE resumes SET revision=1, payload=X'00' WHERE hash='$other'") }
            assertFalse("A damaged record stays refused", store.recover())
            store.close()
            assertFalse("A closed store never reopens", store.recover())
        }
    }

    @Test fun staleWriterCannotOverwriteRetirementOrIndependentReAdd() {
        val root = root()
        open(root).use { first ->
            first.save(hash, "original".toByteArray())
            open(root).use { second ->
                second.removeIntent(hash); second.removeCommit(hash)
                second.save(hash, "independent re-Add".toByteArray())
                // Even a byte-identical callback must not falsely acknowledge
                // a cached snapshot from before another writer's retirement.
                refused { first.save(hash, "original".toByteArray()) }
            }
        }
        open(root).use { restored ->
            assertArrayEquals("independent re-Add".toByteArray(), restored.current(hash))
        }
    }

    @Test fun corruptCommittedDatabaseNeverFallsBackToStaleLegacyStateOrDeletesDatabase() {
        val root = root()
        val old = File(root, "$hash.resume").apply { writeText("obsolete snapshot") }
        open(root).use { it.removeIntent(hash); it.removeCommit(hash) }
        sql(root).use { it.execSQL("UPDATE resumes SET phase='SAVED', payload=X'01', digest='forged'") }
        val before = file(root).readBytes()
        refused { open(root).close() }
        assertArrayEquals(before, file(root).readBytes())
        assertEquals("obsolete snapshot", old.readText())
    }

    @Test fun missingOrZeroedAuthoritativeDatabaseCannotReimportRetiredLegacyJobs() {
        val root = root()
        val old = File(root, "$hash.resume").apply { writeText("obsolete snapshot") }
        open(root).use { it.removeIntent(hash); it.removeCommit(hash) }
        Files.delete(file(root).toPath())
        refused { open(root).close() }
        assertFalse("Missing committed state must not create a replacement database", file(root).exists())
        file(root).writeBytes(ByteArray(0))
        val namespace = requireNotNull(file(root).parentFile)
        // This is *authoritative* state: a zero-length replacement may be
        // corrupt/power-interrupted, but SQLite open must not silently
        // initialize or mutate it before refusing to resurrect old jobs.
        val before = requireNotNull(namespace.listFiles()).associate {
            it.name to it.readBytes()
        }
        assertTrue("Zeroed authoritative database fixture is not empty",
            file(root).length() == 0L)
        refused { open(root).close() }
        assertEquals("Refused zeroed database must remain byte-for-byte empty",
            0L, file(root).length())
        assertEquals("Refusing an authoritative zeroed database cannot create sidecars",
            before.keys, requireNotNull(namespace.listFiles()).map { it.name }.toSet())
        for ((name, bytes) in before) {
            assertArrayEquals("Refused open changed authoritative entry $name",
                bytes, File(namespace, name).readBytes())
        }
        assertEquals("obsolete snapshot", old.readText())
    }

    @Test fun unknownDatabaseContentsArePreservedAndNeverResetByCorruptionHandler() {
        val root = root()
        open(root).close()
        val foreign = "not a SQLite database".toByteArray()
        file(root).writeBytes(foreign)
        refused { open(root).close() }
        assertArrayEquals(foreign, file(root).readBytes())
    }

    @Test fun foreignSymlinkOrHardlinkDatabaseIsRejectedWithoutChangingItsEntryOrBytes() {
        val root = root()
        open(root).close()
        val victim = File(temp.root, "foreign").apply { writeText("preserve unrelated bytes") }
        Files.delete(file(root).toPath())
        Files.createSymbolicLink(file(root).toPath(), victim.toPath())
        refused { open(root).close() }
        assertTrue(Files.isSymbolicLink(file(root).toPath()))
        assertEquals("preserve unrelated bytes", victim.readText())
        Files.delete(file(root).toPath())
        Files.createLink(file(root).toPath(), victim.toPath())
        refused { open(root).close() }
        assertTrue(Files.isSameFile(file(root).toPath(), victim.toPath()))
        assertEquals("preserve unrelated bytes", victim.readText())
    }

    @Test fun uncommittedInitialMigrationCanRetryFromIntactHistory() {
        val root = root()
        LocalResumeEventStore.open(root, emptyList()).save(hash, "legacy intact".toByteArray())
        open(root).close()
        // Simulate the pre-commit state of a first import. SQLite rolls back
        // schema, row and version as one transaction; original inputs remain.
        Files.delete(File(file(root).parentFile, "authority").toPath())
        sql(root).use { database ->
            database.execSQL("DROP TABLE resumes")
            database.execSQL("DROP TABLE resume_metainfo")
            database.execSQL("PRAGMA application_id=0")
            database.version = 0
            database.beginTransaction()
            try { database.execSQL("CREATE TABLE resumes (incomplete TEXT)") }
            finally { database.endTransaction() }
        }
        open(root).use { restored ->
            assertArrayEquals("legacy intact".toByteArray(), restored.current(hash))
        }
    }

    @Test fun committedImportBeforeAuthorityReceiptResumesWithoutReimportingLegacyFiles() {
        val root = root()
        val legacy = File(root, "$hash.resume").apply { writeText("old snapshot") }
        open(root).use { it.save(hash, "committed database".toByteArray()) }
        // Interrupted receipt publication after a valid SQL commit: use the
        // committed schema/state and finish publishing authority before use.
        Files.delete(File(file(root).parentFile, "authority").toPath())
        open(root).use { assertArrayEquals("committed database".toByteArray(), it.current(hash)) }
        assertTrue(File(file(root).parentFile, "authority").isFile)
        assertEquals("old snapshot", legacy.readText())
    }

    @Test fun identityUpgradeKeepsLegacyPayloadRevisionAndPendingRemovalWithoutInferringSha1() {
        val root = root()
        val payload = "original legacy resume".toByteArray()
        val retired = "b".repeat(40)
        open(root).close()
        sql(root).use { database ->
            database.execSQL("DROP TABLE resumes")
            database.execSQL("DROP TABLE resume_metainfo")
            database.execSQL("CREATE TABLE resumes (hash TEXT PRIMARY KEY NOT NULL, phase TEXT NOT NULL, " +
                "payload BLOB, digest TEXT, source TEXT NOT NULL, problem TEXT, revision INTEGER NOT NULL)")
            database.execSQL("INSERT INTO resumes VALUES (?, 'SAVED', ?, ?, ?, NULL, 42)",
                arrayOf(hash, payload, MessageDigest.getInstance("SHA-256").digest(payload).toHexString(), "$hash.resume"))
            database.execSQL("INSERT INTO resumes VALUES (?, 'REMOVE_INTENT', NULL, NULL, ?, NULL, 9)",
                arrayOf(retired, "$retired.resume-event"))
            database.version = 1
        }
        open(root).use { migrated ->
            assertArrayEquals(payload, migrated.current(hash))
            assertNull(migrated.boundIdentity(hash))
            assertEquals(listOf(retired), migrated.pendingRemovals())
            assertFalse(migrated.canRegister(retired))
        }
        sql(root).use { database ->
            assertEquals(3, database.version)
            database.rawQuery("SELECT revision, source FROM resumes WHERE hash=?", arrayOf(hash)).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(42, cursor.getInt(0))
                assertEquals("$hash.resume", cursor.getString(1))
            }
        }
    }

    @Test fun typedBindingRefusesConflictingOrStaleSnapshotsAndKeepsTheFullDigestUntilRetirement() {
        val root = root()
        val payload = "exact resume".toByteArray()
        val v2 = TorrentIdentity(null, hash + "b".repeat(24))
        val conflict = TorrentIdentity(null, hash + "c".repeat(24))
        open(root).use { current ->
            current.save(hash, payload)
            open(root).use { stale ->
                assertFalse(current.bindVerifiedIdentity(hash, byteArrayOf(1), v2))
                assertTrue(current.bindVerifiedIdentity(hash, payload, v2))
                assertFalse(current.bindVerifiedIdentity(hash, payload, conflict))
                refused { stale.bindVerifiedIdentity(hash, payload, conflict) }
                assertArrayEquals(payload, current.current(hash))
            }
        }
        open(root).use { restored ->
            assertEquals(v2, restored.boundIdentity(hash))
            restored.save(hash, "new native checkpoint".toByteArray())
            assertEquals(v2, restored.boundIdentity(hash))
            restored.removeIntent(hash)
            assertEquals(v2, restored.boundIdentity(hash))
            assertFalse(restored.bindVerifiedIdentity(hash, payload, v2))
            restored.removeCommit(hash)
            restored.save(hash, "separately added job".toByteArray())
            assertNull(restored.boundIdentity(hash))
        }
    }

    @Test fun metainfoUpgradeRetainsExactDefinitionAndDetectsAChangedBlobAfterReopen() {
        val root = root()
        val metainfo = requireNotNull(javaClass.getResourceAsStream("/bep52/v2.torrent")).use { it.readBytes() }
        val identity = TorrentMetainfoReader.inspectV2(metainfo).identity
        val key = identity.legacyLocator()
        val snapshot = byteArrayOf(1, 3, 5)
        open(root).use {
            it.save(key, snapshot)
            assertTrue(it.bindVerifiedIdentity(key, snapshot, identity))
        }
        sql(root).use { database ->
            database.execSQL("DROP TABLE resume_metainfo")
            database.version = 2
        }
        open(root).use { upgraded ->
            assertArrayEquals(snapshot, upgraded.current(key))
            assertEquals(identity, upgraded.boundIdentity(key))
            assertNull(upgraded.retainedMetainfo(key))
            assertFalse(upgraded.bindVerifiedIdentity(key, snapshot, identity, metainfo.copyOf(12)))
            assertTrue(upgraded.bindVerifiedIdentity(key, snapshot, identity, metainfo))
            assertTrue(upgraded.bindVerifiedIdentity(key, snapshot, identity, metainfo))
            assertFalse(upgraded.bindVerifiedIdentity(key, snapshot, identity, metainfo.copyOf(12)))
            upgraded.save(key, byteArrayOf(2, 4, 6))
        }
        open(root).use { assertArrayEquals(metainfo, it.retainedMetainfo(key)) }
        sql(root).use { database ->
            database.execSQL("UPDATE resume_metainfo SET definition=? WHERE hash=?",
                arrayOf(metainfo.copyOf().apply { this[lastIndex] = 0 }, key))
        }
        open(root).use { reopened ->
            refused { reopened.retainedMetainfo(key) }
            assertArrayEquals(byteArrayOf(2, 4, 6), reopened.current(key))
            reopened.removeIntent(key)
        }
        open(root).use { reopened ->
            assertEquals(listOf(key), reopened.pendingRemovals())
            reopened.removeCommit(key)
            reopened.save(key, snapshot)
            assertNull(reopened.retainedMetainfo(key))
            assertNull(reopened.boundIdentity(key))
        }
    }
}
