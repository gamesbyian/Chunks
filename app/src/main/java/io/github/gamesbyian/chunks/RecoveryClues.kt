package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.media.ChunksMedia
import io.github.gamesbyian.chunks.media.MediaCandidate
import io.github.gamesbyian.chunks.media.MediaKind
import io.github.gamesbyian.chunks.media.MediaTransferKey
import io.github.gamesbyian.chunks.model.RecoveryCategory
import io.github.gamesbyian.chunks.model.RecoveryHints
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.security.MessageDigest
import org.json.JSONObject
import org.json.JSONArray

/** What Chunks already knows about a transfer that may say where to look for its files first. Reads nothing remote. */
internal object RecoveryClues {
    /** Call off the main thread. An unavailable or wrong media record only costs search order. */
    fun of(context: Context, key: UnifiedTransferKey?, vararg names: String?): RecoveryHints {
        val match = key?.let {
            try { ChunksMedia.get(context).controller.confirmedMatch(MediaTransferKey.of(it)) } catch (_: Exception) { null }
        }
        return with(match, names.filterNotNull())
    }

    fun with(match: MediaCandidate?, names: List<String>) = RecoveryHints(
        names = (names + listOfNotNull(match?.title, match?.originalTitle) + match?.aliases.orEmpty()).distinct(),
        category = match?.kind?.let(::category), year = match?.year, season = match?.season)

    private fun category(kind: MediaKind): RecoveryCategory? = when (kind) {
        MediaKind.TV_SERIES, MediaKind.TV_SEASON, MediaKind.TV_EPISODE -> RecoveryCategory.TV
        MediaKind.MOVIE -> RecoveryCategory.MOVIES
        MediaKind.MUSIC_ALBUM -> RecoveryCategory.MUSIC
        MediaKind.AUDIOBOOK -> RecoveryCategory.AUDIOBOOKS
        MediaKind.BOOK, MediaKind.MAGAZINE -> RecoveryCategory.BOOKS
        MediaKind.COMIC -> RecoveryCategory.COMICS
        MediaKind.GAME -> RecoveryCategory.GAMES
        MediaKind.SOFTWARE, MediaKind.DISC_IMAGE -> RecoveryCategory.SOFTWARE
        else -> null
    }
}

/**
 * A few folders, relative to one searched root, where a confirmed and fully checked recovery found its files.
 * They only put those folders earlier in the next search of that same root. A remote root is one account's exact
 * saved file access, so another account, server, host key or folder never sees them. Removing that access or the
 * account removes them. Holds no credentials, transfer names or file lists.
 *
 * Unlike [RecentRemotePlaceStore] these are never offered as a place to add to.
 */
internal class RecoveryPlaceMemory(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @JvmInline value class Scope internal constructor(val key: String)

    /** Full paths below [root], most recent first. */
    fun earlier(scope: Scope, root: String): List<String> = synchronized(lock) { read(scope) }.map { full(root, it) }

    /** Full paths below [root] of folders found moved as a whole, most recent first: where each was, and is. */
    fun moved(scope: Scope, root: String): List<Pair<String, String>> = synchronized(lock) { readMoved(scope) }
        .map { (from, to) -> full(root, from) to full(root, to) }

    /** [was] only for a transfer whose own folder was found unchanged somewhere else, never for gathered or renamed files. */
    fun remember(scope: Scope, root: String, folder: String, was: Pair<String, String>? = null) {
        val relative = below(root, folder) ?: return
        val move = was?.let { (from, to) -> below(root, from)?.let { old -> below(root, to)?.let { new -> shared(old, new) } } }
        synchronized(lock) {
            val folders = (listOf(relative) + read(scope)).distinct().take(MAX_FOLDERS)
            // What was last seen moving from one place replaces any older answer for it, and for the way back.
            val moves = (listOfNotNull(move) + readMoved(scope).filter { move == null || it.first != move.first && it.first != move.second })
                .take(MAX_FOLDERS)
            val edit = prefs.edit()
            val others = prefs.all.keys - scope.key
            if (others.size >= MAX_SCOPES) others.sortedBy { at(it) }.take(others.size - MAX_SCOPES + 1).forEach { edit.remove(it) }
            edit.putString(scope.key, JSONObject().put("at", System.currentTimeMillis()).put("in", JSONArray(folders))
                .put("moved", JSONArray(moves.map { JSONArray(listOf(it.first, it.second)) })).toString()).commit()
        }
    }

    fun forget(scope: Scope) { synchronized(lock) { prefs.edit().remove(scope.key).commit() } }

    fun forgetClient(clientId: String) = forgetAll(clientPrefix(clientId))

    fun forgetDevice() = forgetAll(DEVICE)

    private fun forgetAll(prefix: String) { synchronized(lock) {
        val edit = prefs.edit()
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach { edit.remove(it) }
        edit.commit()
    } }

    private fun at(key: String): Long = try { JSONObject(prefs.getString(key, null).orEmpty()).getLong("at") } catch (_: Exception) { 0 }

    private fun full(root: String, relative: String) = if (relative.isEmpty()) root else "$root/$relative"

    private fun below(root: String, folder: String): String? =
        if (folder != root && !folder.startsWith("$root/")) null
        else folder.removePrefix(root).removePrefix("/").takeIf(::usable)

    private fun usable(relative: String) = relative.length <= MAX_PATH && relative.split('/').none { it == ".." }

    /** The highest folders that explain the move: the names both paths still end in moved along with them. */
    private fun shared(from: String, to: String): Pair<String, String>? {
        if (from == to) return null
        val old = from.split('/').filter { it.isNotEmpty() }
        val new = to.split('/').filter { it.isNotEmpty() }
        var same = 0
        while (same < minOf(old.size, new.size) && old[old.lastIndex - same] == new[new.lastIndex - same]) same++
        return old.dropLast(same).joinToString("/") to new.dropLast(same).joinToString("/")
    }

    private fun readMoved(scope: Scope): List<Pair<String, String>> = try {
        prefs.getString(scope.key, null)?.let { raw ->
            val moves = JSONObject(raw).optJSONArray("moved") ?: JSONArray()
            (0 until minOf(moves.length(), MAX_FOLDERS)).map { moves.getJSONArray(it) }.map { it.getString(0) to it.getString(1) }
                .filter { (from, to) -> from != to && usable(from) && usable(to) }
        }.orEmpty()
    } catch (_: Exception) { emptyList() }

    private fun read(scope: Scope): List<String> = try {
        prefs.getString(scope.key, null)?.let { raw ->
            val folders = JSONObject(raw).getJSONArray("in")
            (0 until minOf(folders.length(), MAX_FOLDERS)).map { folders.getString(it) }
                .filter(::usable)
        }.orEmpty()
    } catch (_: Exception) { emptyList() }

    companion object {
        private const val PREFS = "chunks_recovery_places_v1"
        private const val DEVICE = "d_"
        const val MAX_FOLDERS = 4
        const val MAX_SCOPES = 32
        private const val MAX_PATH = 2_000
        private val lock = Any()

        private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toHexString()
        private fun clientPrefix(clientId: String) = "r_${digest(clientId)}_"

        fun remote(clientId: String, rule: RemotePathRule) = Scope(clientPrefix(clientId) + digest(rule.remoteRoot + "\u0000" + rule.treeUri))
        fun device(root: String) = Scope(DEVICE + digest(root))
    }
}
