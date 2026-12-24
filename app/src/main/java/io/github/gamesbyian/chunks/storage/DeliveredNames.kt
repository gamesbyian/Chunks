package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Conflict
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Held
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Member
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.State
import java.util.UUID

/**
 * What a folder delivery does with names on the server that are already taken (O105). A different file stays as it is
 * and is listed for review with the size and SHA-256 it had. Once that exact file was approved for replacement, the
 * new one is uploaded first, the old one moves aside under a private name, and it is removed only after the new one
 * was read back. Each step is recorded before the server can act on it, so an interruption loses neither.
 */
internal class DeliveredNames(
    private val files: Files, private val state: () -> State, private val record: (State) -> Unit
) {
    /** One server's own operations, on paths below the delivered folder. */
    interface Files {
        /** The file at [path], read in full, or null when nothing is there. Anything but a file is a [Conflict]. */
        fun held(path: List<String>, expected: Long): Held?
        /** Never replaces anything at [to]. */
        fun move(from: List<String>, to: List<String>)
        fun remove(path: List<String>)
    }

    private val different = LinkedHashMap<String, Held>()
    /** The member whose approved old file still has its name. */
    private var replacing: String? = null

    /** Delivers one member, or lists the different file that has its name. */
    fun settle(member: Member, discardPart: () -> Unit, upload: () -> Unit) {
        val key = member.key
        val there = files.held(member.path, member.size)
        val approved = there != null && key in state().replace && state().held[key] == there
        if (approved && key !in state().sent) member.read { _, sha256 ->
            // The same bytes need no replacement.
            if (there?.sha256 == sha256) record(state().copy(sent = state().sent + (key to sha256)))
        }
        val found = if (there == null || approved && there.sha256 != state().sent[key]) {
            replacing = key.takeIf { there != null }
            upload()
            replacing = null
            files.held(member.path, member.size) ?: throw Conflict("$key is no longer on the server.")
        } else there
        if (found.sha256 != state().sent[key]) {
            different[key] = found
            return
        }
        if (state().partOf == key) discardPart()
        removeReplaced(key)
        val done = state().let { it.copy(verified = it.verified + key, held = it.held - key, replace = it.replace - key) }
        record(if (done.asideOf == key) done.copy(aside = null, asideOf = null) else done)
    }

    /** Whether [key]'s name may be taken while its new file is still being sent. */
    fun mayBeTaken(key: String) = key in state().replace

    /** Called with the new file complete, just before it gets [member]'s name. */
    fun makeRoom(member: Member) {
        if (replacing != member.key) return
        val earlier = state().aside
        if (earlier != null && (state().asideOf != member.key || files.held(listOf(earlier), 0) != null))
            throw Conflict("A replaced copy of ${state().asideOf} is still on the server as $earlier.")
        val name = earlier ?: (".chunks-" + UUID.randomUUID().toString().replace("-", "") + ".old")
        record(state().copy(aside = name, asideOf = member.key))
        files.move(member.path, listOf(name))
    }

    private fun removeReplaced(key: String) {
        val name = state().aside?.takeIf { state().asideOf == key } ?: return
        val approved = state().held[key]
        val old = files.held(listOf(name), approved?.size ?: 0) ?: return
        if (old != approved) throw Conflict("The file $key replaces has changed. It is kept on the server as $name.")
        files.remove(listOf(name))
    }

    /** Gives an old file that was moved aside its name back, unless something has that name now. */
    fun restore(): Boolean {
        val name = state().aside ?: return true
        val path = requireNotNull(state().asideOf).split('/')
        if (files.held(listOf(name), 0) != null) {
            if (files.held(path, 0) != null) return false
            files.move(listOf(name), path)
        }
        record(state().copy(aside = null, asideOf = null))
        return true
    }

    /** Keeps what was found for review, and stops when something was. */
    fun finish() {
        if (state().held != different || state().replace.isNotEmpty())
            record(state().copy(held = different.toMap(), replace = emptySet()))
        val first = different.keys.firstOrNull() ?: return
        throw Conflict(when {
            different.size > 1 -> "${different.size} files on the server are different from yours."
            first in state().sent -> "The server's copy of $first is different."
            else -> "$first was put there by something else."
        })
    }
}
