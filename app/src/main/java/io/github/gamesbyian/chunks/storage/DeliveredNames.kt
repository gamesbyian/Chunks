package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.storage.FolderDelivery.Conflict
import io.github.gamesbyian.chunks.storage.FolderDelivery.Held
import io.github.gamesbyian.chunks.storage.FolderDelivery.Member
import io.github.gamesbyian.chunks.storage.FolderDelivery.State
import java.util.UUID
import io.github.gamesbyian.chunks.l10n.tr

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

    /** The unfinished member still needs delivery. The provider decides whether the retained part can be used. */
    fun remainingPart(members: List<Member>): Member? {
        val current = state()
        val key = current.partOf ?: return null
        if (key in current.verified) return null
        return members.firstOrNull { it.key == key }
    }

    /** Continue known members in order and settle their independent destination observations. */
    fun deliverMembers(members: List<Member>, discardPart: () -> Unit, progress: (Long) -> Unit,
                       upload: (Member, (Long) -> Unit) -> Unit) {
        if (members.none { it.key == state().asideOf }) restore()
        var settled = 0L
        for (member in members) {
            val before = settled
            if (member.key !in state().verified) settle(member, discardPart) {
                if (state().partOf != member.key) discardPart()
                upload(member) { progress(before + it) }
                progress(before + member.size)
            }
            settled += member.size
            progress(settled)
        }
        finish()
    }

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
            files.held(member.path, member.size) ?: throw Conflict(tr("storage.delivered_names.is_no_longer_there",
                "{key} is no longer there.",
                key))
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

    /** In the same folder as the file it replaces: not every storage app can move files between folders. */
    private fun beside(key: String, name: String) = key.split('/').dropLast(1) + name

    /** Called with the new file complete, just before it gets [member]'s name. */
    fun makeRoom(member: Member) {
        if (replacing != member.key) return
        val earlier = state().aside
        if (earlier != null && (state().asideOf != member.key || files.held(beside(member.key, earlier), 0) != null))
            throw Conflict(tr("storage.delivered_names.a_replaced_copy_of_is_still_there",
                "A replaced copy of {asideOf} is still there as {earlier}.",
                state().asideOf, earlier))
        val name = earlier ?: (".chunks-" + UUID.randomUUID().toString().replace("-", "") + ".old")
        record(state().copy(aside = name, asideOf = member.key))
        files.move(member.path, beside(member.key, name))
    }

    private fun removeReplaced(key: String) {
        val name = state().aside?.takeIf { state().asideOf == key } ?: return
        val approved = state().held[key]
        val old = files.held(beside(key, name), approved?.size ?: 0) ?: return
        if (old != approved) throw Conflict(tr("storage.delivered_names.the_file_replaces_has_changed_it_is",
            "The file {key} replaces has changed. It is kept there as {name}.",
            key, name))
        files.remove(beside(key, name))
    }

    /** Gives an old file that was moved aside its name back, unless something has that name now. */
    fun restore(): Boolean {
        val name = state().aside ?: return true
        val path = requireNotNull(state().asideOf).split('/')
        val aside = beside(requireNotNull(state().asideOf), name)
        if (files.held(aside, 0) != null) {
            if (files.held(path, 0) != null) return false
            files.move(aside, path)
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
            different.size > 1 -> tr("storage.delivered_names.files_there_are_different_from_yours",
                "{differentCount} files there are different from yours.",
                different.size)
            first in state().sent -> tr("storage.delivered_names.the_copy_of_there_is_different",
                "The copy of {first} there is different.",
                first)
            else -> tr("storage.delivered_names.was_put_there_by_something_else", "{first} was put there by something else.", first)
        })
    }
}
