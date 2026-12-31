package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Private, device-local user notes. Exact authenticated account scope + verified
 * infohash; no transfer metadata, engine, tracker, file or provider mutation.
 * A note is a separate Chunks field. Sharing requires an enabled exact owner and a fresh review of the note.
 */
internal class TransferNotesStore(context: Context) {
    companion object {
        const val MAX_LENGTH = 4_000
        private val lock = Any()
        // commit(false) can change SharedPreferences' process-memory cache. Keep that
        // exact key fenced across editor/store instances until an explicit successful
        // commit. A fresh process instead reads the actual persisted preference.
        private val unverifiedKeys = mutableSetOf<String>()
        private val exportEpoch = MutableStateFlow(0L)
        val exportRevision = exportEpoch.asStateFlow()
    }

    enum class SaveStatus { VERIFIED, CONFLICT, UNVERIFIED }
    data class SaveResult<T>(val status: SaveStatus, val observed: T)
    data class Observation(val text: String, val writeUnverified: Boolean)
    data class Annotations(val values: List<TransferAnnotation>, val writeUnverified: Boolean)

    private val prefs = context.applicationContext.getSharedPreferences(
        "chunks_private_transfer_notes_v1", Context.MODE_PRIVATE
    )

    /** Missing is empty. Unreadable or invalid stored data must not become a writable empty note. */
    fun read(scope: String, hash: String): Observation = synchronized(lock) {
        val key = key(scope, hash)
        Observation(readKey(key), key in unverifiedKeys)
    }

    class EarlierNote(val owner: LocalVerifiedInfohashes, val text: String) {
        override fun toString() = "Earlier Local note"
    }

    /** An explicit Local-only review, never a fallback for display, searching or sharing. */
    fun earlierNote(owner: LocalVerifiedInfohashes): EarlierNote? = synchronized(lock) {
        val v1 = owner.earlierV1 ?: return@synchronized null
        val pair = owner.identity
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val target = key(scope, pair.encode())
        if (target in unverifiedKeys || prefs.contains(target)) return@synchronized null
        val previous = read(scope, v1)
        if (previous.writeUnverified || previous.text.isBlank()) null else EarlierNote(owner, previous.text)
    }

    fun copyEarlierNote(selection: EarlierNote, current: LocalVerifiedInfohashes?,
                        allowed: () -> Boolean): Boolean = synchronized(lock) {
        if (current == null || selection.owner != current || earlierNote(current)?.text != selection.text || !allowed())
            return@synchronized false
        save(TransferCollectionStore.LOCAL_ENGINE_SCOPE, current.identity.encode(), "", selection.text)
            .status == SaveStatus.VERIFIED
    }

    class EarlierAnnotations(val owner: LocalVerifiedInfohashes, val rows: List<TransferAnnotation>) {
        override fun toString() = "Earlier Local annotations"
    }

    fun earlierAnnotations(owner: LocalVerifiedInfohashes): EarlierAnnotations? = synchronized(lock) {
        val v1 = owner.earlierV1 ?: return@synchronized null
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val target = key(scope, owner.identity.encode(), "annotations")
        if (target in unverifiedKeys || prefs.contains(target)) return@synchronized null
        val source = readAnnotations(scope, v1)
        if (source.writeUnverified || source.values.isEmpty()) null else EarlierAnnotations(owner, source.values)
    }

    fun copyEarlierAnnotations(selection: EarlierAnnotations, current: LocalVerifiedInfohashes?,
                               allowed: () -> Boolean): Boolean = synchronized(lock) {
        if (current == null || current != selection.owner || earlierAnnotations(current)?.rows != selection.rows)
            return@synchronized false
        saveAnnotations(TransferCollectionStore.LOCAL_ENGINE_SCOPE, current.identity.encode(),
            emptyList(), selection.rows, allowed).status == SaveStatus.VERIFIED
    }

    fun sharingAllowed(scope: String): Boolean = readSharingPermission(sharingKey(scope, "note"))
    fun annotationExportAllowed(scope: String): Boolean = readSharingPermission(sharingKey(scope, "annotations"))

    private fun readSharingPermission(key: String): Boolean = synchronized(lock) {
        key !in unverifiedKeys && prefs.getBoolean(key, false)
    }

    fun setSharingAllowed(scope: String, allowed: Boolean): Boolean =
        saveSharingPermission(sharingKey(scope, "note"), allowed)

    fun setAnnotationExportAllowed(scope: String, allowed: Boolean): Boolean =
        saveSharingPermission(sharingKey(scope, "annotations"), allowed)

    private fun saveSharingPermission(key: String, allowed: Boolean): Boolean = synchronized(lock) {
        exportEpoch.value++
        unverifiedKeys.add(key)
        val editor = prefs.edit()
        if (allowed) editor.putBoolean(key, true) else editor.remove(key)
        val verified = editor.commit() && prefs.getBoolean(key, false) == allowed
        if (verified) unverifiedKeys.remove(key)
        verified
    }

    /** The bytes contain exactly the user's reviewed saved text, with no transfer or account metadata added. */
    fun reviewedShareBytes(scope: String, hash: String, reviewed: String): ByteArray? = synchronized(lock) {
        if (matchesReviewedExport(scope, hash, reviewed)) reviewed.toByteArray(Charsets.UTF_8) else null
    }

    /** Store proof is gathered off the UI thread. A new note or permission write revokes it before committing. */
    fun reviewedNoteExportRevision(scope: String, hash: String, reviewed: String): Long? = synchronized(lock) {
        exportEpoch.value.takeIf { matchesReviewedExport(scope, hash, reviewed) }
    }

    private fun matchesReviewedExport(scope: String, hash: String, reviewed: String): Boolean {
        if (reviewed.isEmpty() || !sharingAllowed(scope) || !Charsets.UTF_8.newEncoder().canEncode(reviewed)) return false
        val note = read(scope, hash)
        return !note.writeUnverified && note.text == reviewed
    }

    /** Compare the last reviewed value, commit explicitly, then observe the same key. */
    fun save(scope: String, hash: String, expected: String, proposed: String): SaveResult<String> =
        synchronized(lock) {
            val key = key(scope, hash)
            require(valid(proposed)) { "Invalid private transfer data" }
            val before = readKey(key)
            if (before != expected) SaveResult(SaveStatus.CONFLICT, before)
            else commitValue(key, before, proposed)
        }

    fun readAnnotations(scope: String, hash: String): Annotations = synchronized(lock) {
        val key = key(scope, hash, "annotations")
        Annotations(TransferAnnotation.decode(readKey(key)), key in unverifiedKeys)
    }

    fun saveAnnotations(scope: String, hash: String, reviewed: List<TransferAnnotation>,
        proposed: List<TransferAnnotation>, authorize: () -> Boolean = { true }): SaveResult<Annotations> =
        synchronized(lock) {
            val key = key(scope, hash, "annotations")
            val before = readKey(key)
            val observed = TransferAnnotation.decode(before)
            if (observed != reviewed || !authorize()) {
                return@synchronized SaveResult(SaveStatus.CONFLICT, Annotations(observed, key in unverifiedKeys))
            }
            val rows = proposed.toList()
            val encoded = TransferAnnotation.encode(rows)
            require(valid(encoded)) { "Invalid private transfer data" }
            val result = commitValue(key, before, encoded)
            val values = when (result.observed) {
                before -> observed
                encoded -> rows
                else -> TransferAnnotation.decode(result.observed)
            }
            SaveResult(result.status, Annotations(values, key in unverifiedKeys))
        }

    fun reviewedAnnotations(scope: String, hash: String, reviewed: List<TransferAnnotation>): Pair<String, Long>? =
        synchronized(lock) {
            if (!matchesReviewedAnnotations(scope, hash, reviewed)) return@synchronized null
            TransferAnnotation.export(reviewed) to exportEpoch.value
        }

    fun annotationReviewStillCurrent(
        scope: String, hash: String, reviewed: List<TransferAnnotation>, revision: Long
    ): Boolean = synchronized(lock) {
        exportEpoch.value == revision && matchesReviewedAnnotations(scope, hash, reviewed)
    }

    private fun matchesReviewedAnnotations(scope: String, hash: String, reviewed: List<TransferAnnotation>): Boolean {
        if (reviewed.isEmpty() || !annotationExportAllowed(scope)) return false
        val saved = readAnnotations(scope, hash)
        return !saved.writeUnverified && saved.values == reviewed
    }

    /** Called under [lock] with the exact observed value and validated proposal. */
    private fun commitValue(key: String, before: String, proposed: String): SaveResult<String> {
        if (before == proposed && key !in unverifiedKeys) return SaveResult(SaveStatus.VERIFIED, before)
        // Explicit same-value recovery must actually re-commit. Exceptions retain the fence.
        exportEpoch.value++
        unverifiedKeys.add(key)
        val editor = prefs.edit()
        if (proposed.isEmpty()) editor.remove(key) else editor.putString(key, proposed)
        val committed = editor.commit()
        val observed = readKey(key)
        val verified = committed && observed == proposed
        if (verified) unverifiedKeys.remove(key)
        return SaveResult(if (verified) SaveStatus.VERIFIED else SaveStatus.UNVERIFIED, observed)
    }

    private fun readKey(key: String): String {
        val value = prefs.getString(key, null).orEmpty()
        check(valid(value)) { "Stored note is invalid" }
        return value
    }

    private fun valid(value: String): Boolean = value.length <= MAX_LENGTH && '\u0000' !in value

    private fun key(scope: String, hash: String, field: String = "note"): String =
        "${field}_" + privateTransferRecordKey(scope, hash)

    private fun sharingKey(scope: String, field: String): String {
        require(scope.isNotBlank() && scope.length <= 8192) { "Invalid exact client scope" }
        return "${field}_share_" + digest(scope)
    }

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).toHexString()
}
