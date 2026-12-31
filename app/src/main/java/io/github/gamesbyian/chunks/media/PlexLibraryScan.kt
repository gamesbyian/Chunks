package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.managerHttp
import io.github.gamesbyian.chunks.ServiceHttpFailure
import io.github.gamesbyian.chunks.ServiceHttpProblem
import io.github.gamesbyian.chunks.ServiceHttp
import io.github.gamesbyian.chunks.ServiceRequestNotSent
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.json.JSONException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O093: one Plex Media Server library scan of exactly one folder, as Plex sees it.
 *
 * Plex's own `GET /library/sections/{key}/refresh?path=` queues a scan of that folder only. The token is checked
 * against the section list immediately before the request, and the folder must lie strictly inside one of the
 * section's own folders. The request is sent at most once and never retried; a lost reply is uncertain. Plex reports
 * no result for the scan, so an accepted request is never shown as a finished scan or as media in the library.
 */
internal class PlexLibraryScan(private val http: ServiceHttp = managerHttp(io.github.gamesbyian.chunks.WebTraffic.PLEX)) {
    data class Section(val key: Int, val title: String, val type: String, val folders: List<String>) {
        fun contains(path: String): Boolean = folders.any { it == path || inside(path, it) }
    }

    sealed interface Sections {
        data class Listed(val sections: List<Section>) : Sections
        data class Refused(val reason: String) : Sections
    }

    sealed interface Outcome {
        /** Nothing was sent. [item]: this folder was refused, not the connection. */
        data class Refused(val reason: String, val item: Boolean = false) : Outcome
        /** Plex accepted the scan request. Its result is not reported. */
        data object Accepted : Outcome
        /** The request may have been received. It is never sent again automatically. */
        data object Uncertain : Outcome
    }

    /** The libraries this token can see, with their folders. */
    suspend fun sections(base: String, token: String, current: () -> Boolean = { true }): Sections {
        if (!TOKEN.matches(token)) return Sections.Refused(TOKEN_FORMAT)
        val (status, bytes) = try {
            runInterruptible(Dispatchers.IO) { http.get(URI("$base/library/sections"), headers(token), current) }
        } catch (e: IOException) {
            return Sections.Refused(reason(e))
        }
        if (status == 401 || status == 403) return Sections.Refused(TOKEN_REFUSED)
        if (status != 200) return Sections.Refused(NOT_PLEX)
        return try {
            val directories = ExactRpcJson.objectBody(String(bytes, Charsets.UTF_8))
                .getJSONObject("MediaContainer").optJSONArray("Directory") ?: return Sections.Listed(emptyList())
            val keys = HashSet<Int>()
            Sections.Listed(List(directories.length()) { i ->
                val d = directories.getJSONObject(i)
                val key = d.getString("key").toInt()
                require(keys.add(key))
                val locations = d.getJSONArray("Location")
                Section(key, d.getString("title"), d.getString("type"),
                    (0 until locations.length()).mapNotNull { MediaManagerImport.normalPath(locations.getJSONObject(it).getString("path")) })
            })
        } catch (_: IOException) {
            Sections.Refused(NOT_PLEX)
        } catch (_: JSONException) {
            Sections.Refused(NOT_PLEX)
        } catch (_: IllegalArgumentException) {
            Sections.Refused(NOT_PLEX)
        }
    }

    data class Page(val matched: Boolean, val next: Int?)

    /** Read only one Plex page. Never return library names, paths or playback information. */
    suspend fun page(base: String, token: String, key: Int, root: String, start: Int,
                     current: () -> Boolean, matches: (String) -> Boolean): Page? {
        if (start !in 0..1_000_000 || !current()) return null
        val listed = (sections(base, token, current) as? Sections.Listed)?.sections ?: return null
        val reviewedRoot = MediaManagerImport.normalPath(root) ?: return null
        val library = listed.singleOrNull { it.contains(reviewedRoot) }?.takeIf { it.key == key } ?: return null
        // The selected library already uniquely owns the root. Only another library rooted
        // below it can claim a file within the reviewed subtree.
        val overlapping = listed.asSequence().filter { it.key != key }.flatMap { it.folders.asSequence() }
            .filter { inside(it, reviewedRoot) }.distinct().toList()
        val type = when (library.type) {
            "movie" -> 1
            "show" -> 4
            "artist" -> 10
            else -> return null
        }
        if (!current()) return null
        val uri = URI("$base/library/sections/$key/all?type=$type&X-Plex-Container-Start=$start&X-Plex-Container-Size=25")
        val (status, bytes) = runInterruptible(Dispatchers.IO) { http.get(uri, headers(token), current) }
        if (status != 200 || !current()) return null
        val body = ExactRpcJson.objectBody(bytes.decodeToString(throwOnInvalidSequence = true)).getJSONObject("MediaContainer")
        if (body.opt("librarySectionID")?.toString() != key.toString() || body.optInt("offset", -1) != start) return null
        val items = body.getJSONArray("Metadata")
        val count = items.length()
        val total = body.getInt("totalSize")
        if (count > 25 || body.getInt("size") != count || total < start + count || (count == 0 && total > start)) return null
        var incomplete = false
        val separator = if (root.startsWith('/')) '/' else '\\'
        for (i in 0 until count) {
            val item = items.getJSONObject(i)
            if (item.has("librarySectionID") && item.opt("librarySectionID")?.toString() != key.toString()) return null
            val media = item.getJSONArray("Media")
            if (media.length() == 0) incomplete = true
            for (j in 0 until media.length()) {
                val parts = media.getJSONObject(j).getJSONArray("Part")
                if (parts.length() == 0) incomplete = true
                for (k in 0 until parts.length()) {
                    val file = parts.getJSONObject(k).opt("file") as? String
                    if (file == null || MediaManagerImport.normalPath(file) != file ||
                        (if (separator == '/') '\\' else '/') in file) {
                        incomplete = true
                        continue
                    }
                    if (!inside(file, root) || overlapping.any { it == file || inside(file, it) }) continue
                    var candidate: String = file
                    var depth = 0
                    while (inside(candidate, root)) {
                        if (++depth > 32) {
                            incomplete = true
                            break
                        }
                        if (matches(candidate)) return Page(true, null)
                        candidate = candidate.substringBeforeLast(separator, "")
                    }
                }
            }
        }
        if (incomplete) return null
        return Page(false, (start + count).takeIf { it < total })
    }

    /** Sends one scan of [path] in section [key], after a fresh check that the folder is inside that section. */
    suspend fun request(base: String, token: String, key: Int, path: String, current: () -> Boolean = { true },
                        onDispatch: () -> Unit = {}): Outcome {
        val folder = MediaManagerImport.normalPath(path) ?: return Outcome.Refused(OUTSIDE, item = true)
        val listed = when (val read = sections(base, token, current)) {
            is Sections.Refused -> return Outcome.Refused(read.reason)
            is Sections.Listed -> read.sections
        }
        val section = listed.firstOrNull { it.key == key } ?: return Outcome.Refused(SECTION_GONE)
        if (!section.contains(folder)) return Outcome.Refused(OUTSIDE, item = true)
        // Another library holding the same folder could take the scan: refuse rather than guess.
        if (listed.any { it.key != key && it.contains(folder) })
            return Outcome.Refused(OTHER_LIBRARY, item = true)
        val uri = URI("$base/library/sections/$key/refresh?path=" + URLEncoder.encode(folder, "UTF-8").replace("+", "%20"))
        onDispatch()
        val (status, _) = try {
            runInterruptible(Dispatchers.IO) { http.sendGet(uri, headers(token), current) }
        } catch (notSent: ServiceRequestNotSent) {
            return Outcome.Refused(reason(notSent))
        } catch (_: IOException) {
            return Outcome.Uncertain
        }
        return when (status) {
            in 200..299 -> Outcome.Accepted
            401, 403 -> Outcome.Refused(TOKEN_REFUSED)
            404 -> Outcome.Refused(SECTION_GONE)
            // A refused or redirected request did not queue a scan.
            in 300..499 -> Outcome.Refused(NOT_PLEX)
            else -> Outcome.Uncertain
        }
    }

    /** Only Chunks' own reasons are shown, in Plex's terms; anything else reads as unreachable. */
    private fun reason(e: IOException) = when ((e as? ServiceHttpFailure)?.problem) {
        ServiceHttpProblem.PRIVATE_ADDRESS -> PRIVATE
        ServiceHttpProblem.INVALID_ADDRESS -> tr("media.plex_library_scan.enter_plexs_https_address", "Enter Plex's https:// address.")
        else -> UNREACHABLE
    }

    private fun headers(token: String) = mapOf("X-Plex-Token" to token, "Accept" to "application/json")

    companion object {
        private val TOKEN = Regex("[A-Za-z0-9_-]{8,128}")
        val TOKEN_FORMAT: String get() = tr("media.plex_library_scan.enter_the_plex_token_letters_digits_and",
            "Enter the Plex token: letters, digits, '-' and '_' only.")
        val TOKEN_REFUSED: String get() = tr("media.plex_library_scan.plex_refused_this_token", "Plex refused this token.")
        val UNREACHABLE: String get() = tr("media.plex_library_scan.plex_could_not_be_reached", "Plex could not be reached.")
        val PRIVATE: String get() = tr("media.plex_library_scan.that_plex_address_is_on_a_private",
            "That Plex address is on a private network or this device. Allow a private address where you set up Plex, or use a public " +
            "HTTPS address, such as Plex's plex.direct address with remote access.")
        val NOT_PLEX: String get() = tr("media.plex_library_scan.that_address_did_not_answer_as_plex",
            "That address did not answer as Plex Media Server.")
        val SECTION_GONE: String get() = tr("media.plex_library_scan.the_plex_library_for_this_handoff_no",
            "The Plex library for this handoff no longer exists. Change this rule to find it again, or remove it.")
        val OUTSIDE: String get() = tr("media.plex_library_scan.this_folder_is_not_inside_the_plex",
            "This folder is not inside the Plex library's folders.")
        val OTHER_LIBRARY: String get() = tr("media.plex_library_scan.another_plex_library_also_contains_this_folder",
            "Another Plex library also contains this folder, so no scan was requested.")

        /** [folder] is strictly below [root], comparing whole path segments. */
        fun inside(folder: String, root: String): Boolean {
            val r = root.trimEnd('/', '\\')
            return r.isNotEmpty() && folder.length > r.length + 1 && folder.startsWith(r) && folder[r.length] in "/\\"
        }

        /** The one library whose folders contain [folder], or null when none or several do. */
        fun sectionFor(sections: List<Section>, folder: String): Section? {
            val path = MediaManagerImport.normalPath(folder) ?: return null
            return sections.singleOrNull { it.contains(path) }
        }
    }
}
