package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.storage.PrivateStateFileReader

import android.database.DatabaseErrorHandler
import android.database.CursorWindow
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.system.Os
import android.system.OsConstants
import android.system.ErrnoException
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * Android's ordinary transactional private metadata store. One row per hash,
 * EXTRA-synchronous DELETE-journal commits, no permanent per-save files.
 * Immutable pre-upgrade inputs are read once and never cleaned up by pathname.
 */
internal class LocalResumeDatabase private constructor(
    private val root: File,
    private var database: SQLiteDatabase,
    private var states: MutableMap<String, State>
) : LocalResumeStore {
    /** Hot identity and removal state. SQLite retains the payload itself. */
    private data class State(
        val key: String,
        val phase: String,
        val checksum: String?,
        val sourceName: String,
        val problem: String? = null,
        val revision: Long = 0L,
        val identity: TorrentIdentity? = null
    )

    /** The one record whose last transaction did not confirm: it holds [before] or [after], and nothing else may differ. */
    private class Doubt(val key: String, val before: State?, val after: State?)

    private var doubt: Doubt? = null
    private var closed = false
    private var uncertainListener: (() -> Unit)? = null
    /**
     * Remove intents that reached storage although the caller was told they had not. Their transfers were never
     * removed, so a new snapshot of the live transfer, or a repeated Remove, may replace them.
     */
    private val undispatchedIntents = HashSet<String>()
    /** One reopening at a time. Taken before this store's own lock, never while holding it. */
    private val reopening = Any()

    @get:Synchronized override val uncertain: Boolean get() = doubt != null

    @Synchronized override fun onUncertain(listener: (() -> Unit)?) { uncertainListener = listener }

    /** Every failure after the first is refused by [healthy] before it can touch storage, so one doubt is enough. */
    private fun doubt(key: String, before: State?, after: State?) {
        if (doubt != null) return
        doubt = Doubt(key, before, after)
        uncertainListener?.invoke()
    }

    companion object {
        internal const val DIRECTORY = "resume-database-v1"
        internal const val DATABASE = "state.sqlite"
        internal const val MAX_PAYLOAD_BYTES = 16 * 1024 * 1024
        private const val APPLICATION_ID = 0x43484b53
        private const val IDENTITY_SCHEMA_VERSION = 2
        private const val METAINFO_SCHEMA_VERSION = 3
        private val HASH = Regex("(?:[a-f0-9]{40}|[a-f0-9]{64})")
        private val PHASES = setOf("EMPTY", "SAVED", "REMOVE_INTENT", "REMOVED", "CORRUPT")
        private val MARKER = "CHUNKS-RESUME-SQLITE-1\n".toByteArray(Charsets.US_ASCII)
        private val AUTHORITY = "CHUNKS-RESUME-SQLITE-AUTHORITY-1\n".toByteArray(Charsets.US_ASCII)

        private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).toHexString()

        private fun syncDirectory(directory: File) {
            val fd = Os.open(directory.absolutePath,
                OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW, 0)
            try {
                if (!OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) throw IOException("Unsafe resume directory")
                Os.fsync(fd)
            } finally { Os.close(fd) }
        }

        private fun namespace(root: File): File {
            require(Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS))
            val directory = File(root, DIRECTORY)
            if (!Files.exists(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(directory.toPath())
                syncDirectory(root)
            }
            if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS))
                throw IOException("Resume database directory is unavailable")
            val marker = File(directory, "format")
            if (!Files.exists(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                if (directory.listFiles()?.isEmpty() != true)
                    throw IOException("Unrecognized resume database directory; files preserved")
                FileChannel.open(marker.toPath(), StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
                    val buffer = ByteBuffer.wrap(MARKER)
                    while (buffer.hasRemaining()) {
                        if (channel.write(buffer) <= 0) throw IOException("Incomplete resume database marker")
                    }
                    channel.force(true)
                }
                syncDirectory(directory)
            }
            if (PrivateStateFileReader.read(marker, MARKER.size.toLong())?.contentEquals(MARKER) != true)
                throw IOException("Unrecognized resume database marker; files preserved")
            val allowed = setOf("format", "authority", DATABASE, "$DATABASE-journal", "$DATABASE-wal", "$DATABASE-shm")
            val files = directory.listFiles() ?: throw IOException("Resume database cannot be listed")
            for (file in files) {
                val stat = try { Os.lstat(file.absolutePath) } catch (failure: ErrnoException) {
                    // SQLite may retire its own journal between list and stat.
                    // A missing main database/marker is still an error.
                    if (failure.errno == OsConstants.ENOENT &&
                        file.name in setOf("$DATABASE-journal", "$DATABASE-wal", "$DATABASE-shm")) continue
                    throw failure
                }
                if (file.name !in allowed || !OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L)
                    throw IOException("Unsafe resume database entry; files preserved")
            }
            return directory
        }

        fun open(root: File, inventory: List<File>): LocalResumeDatabase {
            val directory = namespace(root)
            val file = File(directory, DATABASE)
            val authority = File(directory, "authority")
            val authoritative = Files.exists(authority.toPath(), LinkOption.NOFOLLOW_LINKS)
            if (authoritative &&
                PrivateStateFileReader.read(authority, AUTHORITY.size.toLong())?.contentEquals(AUTHORITY) != true)
                throw IOException("Resume authority receipt is incomplete; files preserved")
            if (authoritative && !Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS))
                throw IOException("Authoritative resume database is missing; legacy restore refused")
            // The marker identifies a dedicated app-private SQLite namespace.
            // Never apply SQLite's default corrupt-database deletion handler.
            val database = SQLiteDatabase.openDatabase(file.absolutePath, null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY or
                    SQLiteDatabase.NO_LOCALIZED_COLLATORS,
                DatabaseErrorHandler { /* Preserve corrupt database and sidecars for recovery. */ })
            try {
                val appId = database.rawQuery("PRAGMA application_id", null).use { cursor ->
                    check(cursor.moveToFirst()); cursor.getInt(0)
                }
                val tables = database.rawQuery(
                    "SELECT name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'", null
                ).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }
                val originalVersion = database.version
                val knownSchema = when (originalVersion) {
                    0 -> !authoritative && appId == 0 && tables.isEmpty()
                    1, IDENTITY_SCHEMA_VERSION -> appId == APPLICATION_ID && tables == setOf("resumes")
                    METAINFO_SCHEMA_VERSION -> appId == APPLICATION_ID && tables == setOf("resumes", "resume_metainfo")
                    else -> false
                }
                if (!knownSchema)
                    throw IOException("Unrecognized resume database schema; files preserved")
                // Empty/version-zero SQLite is possible after an interrupted initial import.
                database.rawQuery("PRAGMA journal_mode=DELETE", null).use { cursor ->
                    if (!cursor.moveToFirst() || !cursor.getString(0).equals("delete", true))
                        throw IOException("Resume database journal mode is unavailable")
                }
                // DELETE journal commits retire their journal by unlink. SQLite
                // documents that FULL may lose the last committed transaction
                // on sudden power loss; EXTRA also syncs that directory entry.
                // In particular, a lost REMOVE_INTENT could resurrect a job.
                database.execSQL("PRAGMA synchronous=EXTRA")
                database.rawQuery("PRAGMA synchronous", null).use { cursor ->
                    if (!cursor.moveToFirst() || cursor.getInt(0) != 3)
                        throw IOException("Durable resume synchronization is unavailable")
                }
                if (originalVersion == 0) {
                    val legacy = LocalResumeEventStore.open(root, inventory)
                    database.beginTransaction()
                    try {
                        database.execSQL("CREATE TABLE resumes (" +
                            "hash TEXT PRIMARY KEY NOT NULL, phase TEXT NOT NULL, payload BLOB, " +
                            "digest TEXT, source TEXT NOT NULL, problem TEXT, revision INTEGER NOT NULL, identity TEXT)")
                        legacy.forEachSnapshot { record ->
                            val checksum = record.payload?.let(::digest)
                            val state = State(record.key, record.phase, checksum, record.sourceName,
                                record.problem, record.revision, record.identity)
                            write(database, state, record.payload)
                        }
                        database.execSQL("PRAGMA application_id=$APPLICATION_ID")
                        createMetainfoTable(database)
                        database.version = METAINFO_SCHEMA_VERSION
                        database.setTransactionSuccessful()
                    } finally { database.endTransaction() }
                    syncDirectory(directory)
                }
                val states = if (originalVersion in 1..IDENTITY_SCHEMA_VERSION) {
                    // Validate and migrate under the same write lock. Legacy locators,
                    // payloads, revisions and removal phases remain as stored.
                    database.beginTransaction()
                    try {
                        if (database.version != originalVersion)
                            throw IOException("Resume schema changed during upgrade; reopen to reconcile")
                        val legacy = readStates(database, legacySchema = originalVersion == 1)
                        if (originalVersion == 1) database.execSQL("ALTER TABLE resumes ADD COLUMN identity TEXT")
                        createMetainfoTable(database)
                        database.version = METAINFO_SCHEMA_VERSION
                        database.setTransactionSuccessful()
                        legacy
                    } finally { database.endTransaction() }
                } else readStates(database, legacySchema = false)
                if (!authoritative) {
                    // Publish only after the imported transaction is committed
                    // and verified, BEFORE any native job can use this store.
                    // Later database loss/truncation must never resurrect the
                    // preserved pre-migration snapshots.
                    FileChannel.open(authority.toPath(), StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
                        val buffer = ByteBuffer.wrap(AUTHORITY)
                        while (buffer.hasRemaining()) {
                            if (channel.write(buffer) <= 0) throw IOException("Incomplete resume authority receipt")
                        }
                        channel.force(true)
                    }
                    syncDirectory(directory)
                }
                return LocalResumeDatabase(root, database, states)
            } catch (failure: Exception) {
                database.close()
                throw failure
            }
        }

        private fun createMetainfoTable(database: SQLiteDatabase) = database.execSQL(
            "CREATE TABLE resume_metainfo (hash TEXT PRIMARY KEY NOT NULL, identity TEXT NOT NULL, " +
                "definition BLOB NOT NULL, digest TEXT NOT NULL)"
        )

        private fun readStates(database: SQLiteDatabase, legacySchema: Boolean): MutableMap<String, State> {
            val states = LinkedHashMap<String, State>()
            // Legacy locator length cannot distinguish SHA-1 from truncated SHA-256.
            val identityColumn = if (legacySchema) "NULL" else "identity"
            database.rawQuery("SELECT hash, phase, payload, digest, source, problem, revision, " +
                "length(payload), $identityColumn FROM resumes ORDER BY hash", null)
                .use { cursor ->
                    // Android's default ~2 MiB window cannot hold a large
                    // supported torrent's resume BLOB. Bound this window
                    // to the existing 16 MiB snapshot limit plus row metadata.
                    (cursor as SQLiteCursor).window = CursorWindow("Chunks resume", MAX_PAYLOAD_BYTES + 64 * 1024L)
                    while (cursor.moveToNext()) {
                        val key = cursor.getString(0)
                        val phase = cursor.getString(1)
                        if (!cursor.isNull(7) && cursor.getLong(7) !in 1L..MAX_PAYLOAD_BYTES.toLong())
                            throw IOException("Resume database payload exceeds supported size")
                        val payload = if (cursor.isNull(2)) null else cursor.getBlob(2)
                        val sha = if (cursor.isNull(3)) null else cursor.getString(3)
                        val source = cursor.getString(4)
                        val problem = if (cursor.isNull(5)) null else cursor.getString(5)
                        val revision = cursor.getLong(6)
                        val encodedIdentity = if (cursor.isNull(8)) null else cursor.getString(8)
                        val identity = encodedIdentity?.let(TorrentIdentity::decode)
                        if (!HASH.matches(key) || phase !in PHASES ||
                            (phase == "SAVED") != (payload != null) ||
                            payload != null && (payload.size !in 1..MAX_PAYLOAD_BYTES || digest(payload) != sha) ||
                            payload == null && sha != null ||
                            (phase == "CORRUPT") != (problem != null) || revision < 0 ||
                            encodedIdentity != null && (identity == null || identity.legacyLocator() != key) ||
                            source !in setOf("$key.resume", "$key.resume-event", "$key.resume-database"))
                            throw IOException("Invalid resume database record; restoration refused")
                        states[key] = State(key, phase, sha, source, problem, revision, identity)
                    }
                }
            return states
        }

        private fun write(database: SQLiteDatabase, record: State, payload: ByteArray?) {
            // Bind values without insertWithOnConflict's error logging of
            // ContentValues (which can contain private transfer identity).
            database.execSQL("INSERT OR REPLACE INTO resumes " +
                "(hash,phase,payload,digest,source,problem,revision,identity) VALUES (?,?,?,?,?,?,?,?)",
                arrayOf(record.key, record.phase, payload, record.checksum,
                    record.sourceName, record.problem, record.revision, record.identity?.encode()))
        }
    }

    private fun healthy() {
        if (doubt != null || !database.isOpen) throw IOException("Resume persistence is uncertain; reopen to reconcile")
    }

    /**
     * Reading every record again can take seconds, so only the swap holds this store's lock: until then each caller is
     * refused at once by [healthy] instead of waiting.
     */
    override fun recover(): Boolean = synchronized(reopening) {
        val unsettled = synchronized(this) {
            if (closed) return false
            val current = doubt ?: return true
            // SQLite rolls an interrupted transaction back from its journal when the next connection opens.
            try { database.close() } catch (_: Exception) { }
            current
        }
        val reopened = try { open(root, emptyList()) } catch (_: Exception) { return false }
        synchronized(this) {
            val found = reopened.states
            val stored = found[unsettled.key]
            val settled = (stored == unsettled.before || stored == unsettled.after) &&
                found.filterKeys { it != unsettled.key } == states.filterKeys { it != unsettled.key }
            if (closed || !settled) {
                // Another writer or damaged storage: neither history is known to be this store's own.
                reopened.close()
                return false
            }
            if (stored?.phase == "REMOVE_INTENT" && stored != unsettled.before) undispatchedIntents += unsettled.key
            database = reopened.database
            states = found
            doubt = null
            return true
        }
    }

    @Synchronized override fun canRegister(key: String): Boolean {
        healthy(); require(HASH.matches(key))
        return states[key]?.phase in setOf(null, "EMPTY", "REMOVED")
    }

    @Synchronized override fun pendingRemovals(): List<String> {
        healthy()
        return states.values.asSequence().filter { it.phase == "REMOVE_INTENT" }
            .map { it.key }.sorted().toList()
    }

    @Synchronized override fun restorableKeys(): List<String> {
        healthy()
        return states.values.mapNotNull { record -> record.key.takeIf { record.phase == "SAVED" } }
    }

    @Synchronized override fun problems(): List<String> { healthy(); return states.values.mapNotNull { it.problem } }

    @Synchronized override fun current(key: String): ByteArray? {
        healthy()
        val state = states[key] ?: return null
        if (state.phase != "SAVED") return null
        return try {
            database.rawQuery("SELECT payload, length(payload) FROM resumes " +
                "WHERE hash=? AND revision=? AND phase='SAVED' AND digest=?",
                arrayOf(key, state.revision.toString(), checkNotNull(state.checksum))).use { cursor ->
                (cursor as SQLiteCursor).window = CursorWindow("Chunks resume", MAX_PAYLOAD_BYTES + 64 * 1024L)
                if (!cursor.moveToFirst() || cursor.getLong(1) !in 1L..MAX_PAYLOAD_BYTES.toLong())
                    throw IOException("Saved resume row changed; reopen to reconcile")
                val payload = cursor.getBlob(0)
                if (digest(payload) != state.checksum)
                    throw IOException("Saved resume checksum differs; reopen to reconcile")
                payload
            }
        } catch (failure: Exception) {
            doubt(key, state, state)
            throw IOException("Resume read requires reopening", failure)
        }
    }

    @Synchronized override fun savedSourceName(key: String): String {
        healthy(); return states[key]?.sourceName ?: "$key.resume-database"
    }

    @Synchronized override fun boundIdentity(key: String): TorrentIdentity? {
        // Which torrent a confirmed record belongs to does not become unknown because another record's save failed.
        doubt?.let { if (it.key != key && !closed) return states[key]?.identity }
        healthy(); return states[key]?.identity
    }

    @Synchronized fun savedV2Keys(): Set<String> {
        healthy()
        return states.values.filter { it.phase == "SAVED" && it.identity?.v2 != null }.mapTo(HashSet()) { it.key }
    }

    /** Save a new stopped v2 registration and its original definition together. */
    @Synchronized fun registerVerifiedV2(
        key: String, snapshot: ByteArray, metainfo: ByteArray, reviewedPlace: File
    ): Boolean {
        if (!canRegister(key) || snapshot.size !in 1..MAX_PAYLOAD_BYTES ||
            metainfo.size !in 1..TorrentMetainfoReader.MAX_BYTES) return false
        val resume = snapshot.copyOf()
        val original = metainfo.copyOf()
        val identity = LocalResumeIdentity.verifyInitialV2Snapshot(resume, original, reviewedPlace) ?: return false
        if (identity.legacyLocator() != key) return false

        val previous = states[key]?.revision
        if (previous == Long.MAX_VALUE) throw IOException("Resume revision exhausted")
        val record = State(key, "SAVED", digest(resume), "$key.resume-database",
            revision = (previous ?: 0L) + 1, identity = identity)
        transact(key, previous, record) {
            write(database, record, resume)
            insertMetainfo(key, identity, original)
        }
        verifyCommittedDefinition(record, identity, resume, original)
        states[key] = record
        return true
    }

    private fun verifyCommittedDefinition(
        committed: State, identity: TorrentIdentity, resume: ByteArray, original: ByteArray
    ) {
        // Observe both committed rows together. Compare the BLOBs in SQLite
        // so the initial resume does not need another large cursor window.
        try {
            val matches = database.compileStatement(
                "SELECT count(*) FROM resumes JOIN resume_metainfo USING(hash) " +
                    "WHERE hash=? AND phase='SAVED' AND revision=? " +
                    "AND resumes.identity=? AND payload=? AND resumes.digest=? " +
                    "AND resume_metainfo.identity=? AND definition=? AND resume_metainfo.digest=?"
            ).use { statement ->
                statement.bindString(1, committed.key)
                statement.bindLong(2, committed.revision)
                statement.bindString(3, identity.encode())
                statement.bindBlob(4, resume)
                statement.bindString(5, digest(resume))
                statement.bindString(6, identity.encode())
                statement.bindBlob(7, original)
                statement.bindString(8, digest(original))
                statement.simpleQueryForLong() == 1L
            }
            if (!matches) throw IOException("Verified registration readback differs")
        } catch (failure: Exception) {
            doubt(committed.key, states[committed.key], committed)
            throw IOException("Resume transaction outcome requires reopening", failure)
        }
    }

    /** A separate bounded read avoids loading the definitions for every cold resume at once. */
    @Synchronized fun retainedMetainfo(key: String): ByteArray? {
        healthy()
        val state = states[key] ?: return null
        if (state.phase != "SAVED") return null
        database.rawQuery("SELECT identity, definition, digest, length(definition) FROM resume_metainfo WHERE hash=?",
            arrayOf(key)).use { cursor ->
            val limit = TorrentMetainfoReader.MAX_BYTES.toLong()
            (cursor as SQLiteCursor).window = CursorWindow("Chunks metainfo", limit + 64 * 1024L)
            if (!cursor.moveToFirst()) return null
            val expectedIdentity = state.identity?.takeIf { it.v2 != null }?.encode()
            if (cursor.getString(0) != expectedIdentity || cursor.getLong(3) !in 1L..limit)
                throw IOException("Retained metainfo does not match the active resume record")
            val metainfo = cursor.getBlob(1)
            if (digest(metainfo) != cursor.getString(2)) throw IOException("Retained metainfo checksum differs")
            return metainfo
        }
    }

    /** Bind only the same active bytes that the caller independently verified. */
    @Synchronized fun bindVerifiedIdentity(
        key: String, bytes: ByteArray, identity: TorrentIdentity, metainfo: ByteArray? = null
    ): Boolean {
        healthy()
        val previous = states[key] ?: return false
        if (identity.legacyLocator() != key || previous.phase != "SAVED" ||
            previous.identity != null && previous.identity != identity ||
            current(key)?.contentEquals(bytes) != true) return false
        val verifiedMetainfo = if (metainfo == null) null else {
            if (identity.v2 == null || metainfo.size !in 1..TorrentMetainfoReader.MAX_BYTES) return false
            metainfo.copyOf()
        }
        if (verifiedMetainfo != null) {
            val retained = retainedMetainfo(key)
            if (retained != null) return retained.contentEquals(verifiedMetainfo)
            val definition = try { TorrentMetainfoReader.inspectV2(verifiedMetainfo) }
            catch (_: Exception) { return false }
            if (definition.identity != identity) return false
        }
        if (previous.identity == identity && verifiedMetainfo == null) return true
        if (previous.revision == Long.MAX_VALUE) throw IOException("Resume revision exhausted")
        val next = previous.copy(revision = previous.revision + 1, identity = identity)
        transact(key, previous.revision, next) {
            database.compileStatement("UPDATE resumes SET identity=?, revision=? WHERE hash=?").use { statement ->
                statement.bindString(1, identity.encode())
                statement.bindLong(2, next.revision)
                statement.bindString(3, key)
                if (statement.executeUpdateDelete() != 1) throw IOException("Resume identity binding was not recorded")
            }
            if (verifiedMetainfo != null) insertMetainfo(key, identity, verifiedMetainfo)
        }
        if (verifiedMetainfo != null) verifyCommittedDefinition(next, identity, bytes, verifiedMetainfo)
        states[key] = next
        return true
    }

    private fun insertMetainfo(key: String, identity: TorrentIdentity, definition: ByteArray) {
        database.execSQL("INSERT INTO resume_metainfo (hash,identity,definition,digest) VALUES (?,?,?,?)",
            arrayOf(key, identity.encode(), definition, digest(definition)))
    }

    private fun commit(key: String, phase: String, bytes: ByteArray?) {
        healthy(); require(HASH.matches(key))
        val previousState = states[key]
        val previous = previousState?.phase
        val allowed = key in undispatchedIntents && phase != "REMOVED" || when (phase) {
            "SAVED", "REMOVE_INTENT" -> previous in setOf(null, "EMPTY", "SAVED", "REMOVED") &&
                (phase != "REMOVE_INTENT" || previous != "REMOVED")
            "REMOVED" -> previous == "REMOVE_INTENT"
            else -> false
        }
        if (!allowed) throw IOException("Unsafe resume database transition")
        if (phase == "SAVED" && (bytes == null || bytes.size !in 1..MAX_PAYLOAD_BYTES))
            throw IOException("Invalid resume snapshot size")
        val identity = previousState?.identity?.takeUnless { phase == "SAVED" && previous == "REMOVED" }
        val previousRevision = previousState?.revision
        if (previousRevision == Long.MAX_VALUE) throw IOException("Resume revision exhausted")
        val payload = bytes?.copyOf()
        val checksum = payload?.let(::digest)
        val record = State(key, phase, checksum, "$key.resume-database",
            revision = (previousRevision ?: 0L) + 1, identity = identity)
        var changed = false
        transact(key, previousRevision, record) {
            if (payload == null || checksum != previousState?.checksum || !matchesPayload(key, payload)) {
                write(database, record, payload)
                changed = true
            }
            if (phase == "REMOVED") database.execSQL("DELETE FROM resume_metainfo WHERE hash=?", arrayOf(key))
        }
        if (changed) states[key] = record
        undispatchedIntents -= key
    }

    /** Called within the revision-checked write transaction. SQLite compares exact bytes. */
    private fun matchesPayload(key: String, payload: ByteArray): Boolean =
        database.compileStatement("SELECT count(*) FROM resumes WHERE hash=? AND payload=?").use { statement ->
            statement.bindString(1, key)
            statement.bindBlob(2, payload)
            statement.simpleQueryForLong() == 1L
        }

    private fun transact(key: String, previousRevision: Long?, after: State, update: () -> Unit) {
        try {
            database.beginTransaction()
            try {
                val observedRevision = database.rawQuery("SELECT revision FROM resumes WHERE hash=?", arrayOf(key))
                    .use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
                if (observedRevision != previousRevision)
                    throw IOException("Resume state changed in another writer; reopen to reconcile")
                update()
                database.setTransactionSuccessful()
            } finally { database.endTransaction() }
        } catch (failure: Exception) {
            doubt(key, states[key], after)
            throw IOException("Resume transaction outcome requires reopening", failure)
        }
    }

    @Synchronized override fun save(key: String, bytes: ByteArray) = commit(key, "SAVED", bytes)
    @Synchronized override fun removeIntent(key: String) = commit(key, "REMOVE_INTENT", null)
    @Synchronized override fun removeCommit(key: String) = commit(key, "REMOVED", null)
    override fun close() = synchronized(reopening) {
        synchronized(this) {
            closed = true
            uncertainListener = null
            database.close()
        }
    }
}
