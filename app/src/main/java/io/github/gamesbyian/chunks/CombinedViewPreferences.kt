package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
import io.github.gamesbyian.chunks.model.TransferRowDensity
import io.github.gamesbyian.chunks.model.TransferRowField
import io.github.gamesbyian.chunks.model.TransferRowPresentation
import io.github.gamesbyian.chunks.model.UnifiedTransferFilter
import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import io.github.gamesbyian.chunks.model.UnifiedSortKey
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Remembers the combined Transfers view (scope, filter, sort, direction, grouping)
 * across restart. A saved subset keeps its exact environment IDs; dynamic
 * All is stored as All so newly enabled environments join it. View state
 * only: it is never an Add destination or command target.
 */
internal class CombinedViewPreferences(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "chunks-combined-view-v1", Context.MODE_PRIVATE
    )

    fun load(): UnifiedTransferQuery = decode(
        try { preferences.getString("view", null) } catch (_: ClassCastException) { null })

    fun save(query: UnifiedTransferQuery): Boolean = synchronized(viewLock) {
        preferences.edit().putString("view", encode(query)).commit()
    }

    fun restoreSetupLayout(expected: UnifiedTransferQuery, next: UnifiedTransferQuery): Boolean = synchronized(viewLock) {
        val current = viewForSetup() ?: return@synchronized false
        val layout = presentationLayout(current)
        if (layout != expected && layout != next) return@synchronized false
        val imported = current.copy(sortKey = next.sortKey, direction = next.direction,
            groupByEnvironment = next.groupByEnvironment, groupByStatus = next.groupByStatus, rowPresentation = next.rowPresentation)
        save(imported) && load() == imported
    }

    fun setupLayout(): UnifiedTransferQuery? = synchronized(viewLock) { viewForSetup()?.let(::presentationLayout) }

    private fun viewForSetup(): UnifiedTransferQuery? = try {
        val raw = preferences.getString("view", null)
        if (raw == null) UnifiedTransferQuery() else decodeExact(raw)
    } catch (_: ClassCastException) { null }

    data class Named(val id: UUID, val name: String, val query: UnifiedTransferQuery, val pinned: Boolean)

    data class NamedCatalog(val views: List<Named>, val recent: List<Named>)

    fun namedCatalog(): NamedCatalog? = synchronized(namedLock) {
        val views = namedViews() ?: return null
        NamedCatalog(views, readRecent().mapNotNull { id -> views.firstOrNull { it.id == id } })
    }

    /** Null distinguishes an unreadable catalog from a fresh empty one. */
    fun namedViews(): List<Named>? = try {
        val raw = preferences.getString(NAMED_VIEWS, null)
        if (raw == null) emptyList() else decodeNamed(raw)
    } catch (_: ClassCastException) {
        null
    }

    fun saveNamed(label: String, query: UnifiedTransferQuery): Boolean = synchronized(namedLock) {
        val name = label.trim()
        if (!validName(name)) return false
        val current = namedViews() ?: return false
        if (current.size >= MAX_NAMED_VIEWS || current.any { it.name.equals(name, ignoreCase = true) }) return false
        val encoded = encode(query)
        val reviewed = decodeExact(encoded) ?: return false
        writeNamed(current + Named(UUID.randomUUID(), name, reviewed, pinned = false))
    }

    fun removeNamed(expected: Named): Boolean = synchronized(namedLock) {
        val current = namedViews() ?: return false
        if (expected !in current) return false
        writeNamed(current - expected, readRecent() - expected.id)
    }

    fun setNamedPinned(expected: Named, pinned: Boolean): Boolean = synchronized(namedLock) {
        val current = namedViews() ?: return false
        val index = current.indexOf(expected)
        if (index < 0) return false
        if (expected.pinned == pinned) return true
        val replacement = current.toMutableList()
        replacement[index] = expected.copy(pinned = pinned)
        writeNamed(replacement)
    }

    /** An exact saved view can be reopened; the same name reused after removal is a new view. */
    fun recordNamedUse(expected: Named): Boolean = synchronized(namedLock) {
        val current = namedViews() ?: return false
        if (expected !in current) return false
        val validIds = current.mapTo(mutableSetOf(), Named::id)
        val earlier = readRecent().filter { it != expected.id && it in validIds }
        preferences.edit().putString(RECENT_NAMED, encodeRecent((listOf(expected.id) + earlier)
            .take(MAX_RECENT_NAMED))).commit()
    }

    fun clearNamedRecents(): Boolean = synchronized(namedLock) {
        preferences.edit().remove(RECENT_NAMED).commit()
    }

    private fun readRecent(): List<UUID> {
        return try {
            val raw = preferences.getString(RECENT_NAMED, null)
            if (raw == null || raw.length > MAX_RECENT_CHARS) return emptyList()
            val array = JSONArray(raw)
            if (array.length() > MAX_RECENT_NAMED) return emptyList()
            val ids = (0 until array.length()).map { index ->
                decodeId(array.opt(index)) ?: return emptyList()
            }
            if (ids.size == ids.toSet().size) ids else emptyList()
        } catch (_: ClassCastException) {
            emptyList()
        } catch (_: org.json.JSONException) {
            emptyList()
        }
    }

    private fun writeNamed(views: List<Named>, knownRecents: List<UUID>? = null): Boolean {
        val array = JSONArray()
        views.forEach {
            array.put(JSONObject().put("id", it.id.toString()).put("name", it.name)
                .put("view", encode(it.query)).put("pinned", it.pinned))
        }
        val encoded = array.toString()
        if (encoded.length > MAX_NAMED_CHARS) return false
        val change = preferences.edit().putString(NAMED_VIEWS, encoded)
        if (knownRecents != null) change.putString(RECENT_NAMED, encodeRecent(knownRecents))
        return change.commit()
    }

    companion object {
        const val MAX_NAMED_VIEWS = 12
        const val MAX_NAME_LENGTH = 48
        const val MAX_RECENT_NAMED = 5
        private const val RECENT_NAMED = "recent-named-views-v1"
        private const val MAX_RECENT_CHARS = 256
        private const val NAMED_VIEWS = "named-views-v1"
        private const val MAX_NAMED_CHARS = 192_000
        private val namedLock = Any()
        private val viewLock = Any()

        /** The visual layout has no inventory scope, saved search or content filter. */
        fun presentationLayout(query: UnifiedTransferQuery): UnifiedTransferQuery = query.copy(scope = EnvironmentViewScope.All,
            search = "", filter = UnifiedTransferFilter.ALL, environmentOrder = emptyList())

        fun validName(name: String): Boolean =
            name.isNotBlank() && name.length <= MAX_NAME_LENGTH && name.none(Char::isISOControl)

        private fun encodeRecent(ids: List<UUID>): String =
            JSONArray(ids.map(UUID::toString)).toString()

        private fun decodeId(value: Any?): UUID? {
            val text = value as? String ?: return null
            return try {
                UUID.fromString(text).takeIf { it.toString() == text }
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun decodeNamed(raw: String): List<Named>? {
            if (raw.length > MAX_NAMED_CHARS) return null
            return try {
                val rows = JSONArray(raw)
                if (rows.length() > MAX_NAMED_VIEWS) return null
                val views = ArrayList<Named>()
                for (index in 0 until rows.length()) {
                    val row = rows.optJSONObject(index) ?: return null
                    val name = row.opt("name") as? String ?: return null
                    val encodedQuery = row.opt("view") as? String ?: return null
                    val query = decodeExact(encodedQuery) ?: return null
                    if (!validName(name) || views.any { it.name.equals(name, ignoreCase = true) }) return null
                    val id = if (row.has("id")) decodeId(row.opt("id")) ?: return null
                    else UUID.nameUUIDFromBytes(("legacy:$name\u0000$encodedQuery").toByteArray(Charsets.UTF_8))
                    val pinned = if (row.has("pinned")) row.opt("pinned") as? Boolean ?: return null else false
                    if (views.any { it.id == id }) return null
                    views += Named(id, name, query, pinned)
                }
                views
            } catch (_: org.json.JSONException) {
                null
            }
        }

        /** A saved scope, search or filter may hide every result without hiding the recovery. */
        fun narrowingActive(query: UnifiedTransferQuery): Boolean =
            query.search.isNotBlank() || query.filter != UnifiedTransferFilter.ALL ||
                query.scope !is EnvironmentViewScope.All

        /** View-only escape hatch; retain the user's chosen sorting and grouping. */
        fun showAll(query: UnifiedTransferQuery): UnifiedTransferQuery =
            query.copy(search = "", filter = UnifiedTransferFilter.ALL,
                scope = EnvironmentViewScope.All)

        /**
         * A saved view load can finish after the user has already touched the
         * screen. In that case keep the user's current input exactly; a stale
         * preference read must not replace a freshly chosen scope or search.
         * This rule has no command or Add-destination implications.
         */
        fun reconcileLoadedView(
            current: UnifiedTransferQuery,
            loaded: UnifiedTransferQuery,
            userInteracted: Boolean
        ): UnifiedTransferQuery = if (userInteracted) current else loaded

        /** Search text is deliberately not persisted. */
        fun encode(query: UnifiedTransferQuery): String {
            val scope = when (val s = query.scope) {
                EnvironmentViewScope.All -> "*"
                is EnvironmentViewScope.Only ->
                    if (s.ids.isEmpty()) "-" else s.ids.map { it.value }.sorted().joinToString(",")
            }
            val grouping = when {
                query.groupByStatus -> "2"
                query.groupByEnvironment -> "1"
                else -> "0"
            }
            val base = listOf(scope, query.sortKey.name, query.direction.name, grouping, query.filter.name)
            val presentation = query.rowPresentation
            val extras = if (presentation == TransferRowPresentation()) emptyList() else listOf(
                if (presentation.textOnly) "1" else "0",
                TransferRowField.entries.filter { it in presentation.fields }.joinToString(",") { it.name }
            )
            val density = presentation.density
            return (if (density == TransferRowDensity.STANDARD) base + extras else base + extras + density.name)
                .joinToString(";")
        }

        /** Anything malformed restores the default view rather than a guessed scope. */
        fun decode(raw: String?): UnifiedTransferQuery = decodeExact(raw) ?: UnifiedTransferQuery()

        private fun decodeExact(raw: String?): UnifiedTransferQuery? {
            val parts = raw?.split(';')?.takeIf { it.size in setOf(4, 5, 7, 8) }
                ?: return null
            val scope = if (parts[0] == "*") EnvironmentViewScope.All
            else if (parts[0] == "-") EnvironmentViewScope.Only(emptySet()) else {
                val raw = parts[0].split(',')
                // One unreadable ID means the saved subset is not what was chosen: use the default.
                if (raw.isEmpty() || raw.any { !TransferListSortStore.validEnvironment(it) } ||
                    raw.toSet().size != raw.size) return null
                val ids = raw.map(::EnvironmentId).toSet()
                EnvironmentViewScope.Only(ids)
            }
            val key = UnifiedSortKey.entries.firstOrNull { it.name == parts[1] } ?: return null
            val direction = UnifiedSortDirection.entries.firstOrNull { it.name == parts[2] }
                ?: return null
            if (parts[3] !in setOf("0", "1", "2") || (parts.size == 4 && parts[3] == "2")) return null
            // Older four-field preferences had no filter; keep their scope and sort intact.
            val filter = if (parts.size == 4) UnifiedTransferFilter.ALL else
                UnifiedTransferFilter.entries.firstOrNull { it.name == parts[4] }
                    ?: return null
            // Ignore unreadable presentation extras without widening the user's saved client scope.
            val fields = parts.getOrNull(6)?.split(',').orEmpty().toSet()
            val density = TransferRowDensity.entries.firstOrNull { it.name == parts.getOrNull(7) }
                ?: TransferRowDensity.STANDARD
            val presentation = TransferRowPresentation(
                textOnly = parts.getOrNull(5) == "1",
                fields = TransferRowField.entries.filterTo(mutableSetOf()) { it.name in fields },
                density = density
            )
            return UnifiedTransferQuery(scope = scope, sortKey = key, direction = direction,
                groupByEnvironment = parts[3] == "1", filter = filter, rowPresentation = presentation,
                groupByStatus = parts[3] == "2")
        }
    }
}
