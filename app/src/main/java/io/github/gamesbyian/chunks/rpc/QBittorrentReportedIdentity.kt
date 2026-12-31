package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.IOException
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/** Two native inventory observations, never metainfo proof or permission to write. */
@ConsistentCopyVisibility
data class QBittorrentReportedIdentity internal constructor(
    val locator: String, val identity: TorrentIdentity, val addedSeconds: Long, val place: String
) {
    init {
        require(identity.v2 != null && locator == identity.v2.take(40))
        require(addedSeconds > 0 && place.startsWith('/') && place.none(Char::isISOControl))
    }

    override fun toString() = "qBittorrent registration (redacted)"

    /** This registration as one place in a reviewed queue. */
    internal val queueOwner get() = io.github.gamesbyian.chunks.engine.LocalFolderOwner(identity, addedSeconds.toString(), place)

    internal companion object {
        /** Old WebUI versions omit both digest fields. Do not reinterpret a partial declaration. */
        fun read(row: JSONObject, hash: String): QBittorrentReportedIdentity? {
            if (!row.has("infohash_v1") && !row.has("infohash_v2")) return null
            val first = row.opt("infohash_v1") as? String ?: invalid()
            val second = row.opt("infohash_v2") as? String ?: invalid()
            if (second.isEmpty()) {
                if (first != hash) invalid()
                return null
            }
            val id = TorrentIdentity.decode("1:$first:$second") ?: invalid()
            if (id.v2?.take(40) != hash || row.opt("hash") != hash) invalid()
            val added = row.exactFileInteger("added_on")?.takeIf { it > 0 } ?: invalid()
            val place = (row.opt("save_path") as? String)?.takeIf {
                it.length <= 4096 && it.startsWith('/') && it.none(Char::isISOControl)
            } ?: invalid()
            return QBittorrentReportedIdentity(hash, id, added, place)
        }

        fun roster(rows: org.json.JSONArray): Map<String, QBittorrentReportedIdentity> {
            val owners = mutableMapOf<String, QBittorrentReportedIdentity>()
            val locators = mutableSetOf<String>()
            val topics = mutableSetOf<String>()
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: invalid()
                val hash = (row.opt("hash") as? String)?.lowercase() ?: invalid()
                if (!locators.add(hash)) invalid()
                val observed = read(row, hash)
                if (observed == null) {
                    if (!topics.add(hash)) invalid()
                } else {
                    if (!topics.add(requireNotNull(observed.identity.v2)) ||
                        observed.identity.v1?.let { topics.add(it) } == false) invalid()
                    owners[hash] = observed
                }
            }
            if (owners.values.any { it.identity.v1?.let(locators::contains) == true }) invalid()
            return owners
        }

        private fun invalid(): Nothing = throw IOException(tr("rpc.q_bittorrent_reported_identity.ambiguous_qbittorrent_registration",
            "Ambiguous qBittorrent registration"))
    }
}

/** Same single digest / encoded pair convention as UnifiedTransferKey.storedIdentity. */
internal val QBittorrentReportedIdentity.receiptHash: String
    get() = if (identity.v1 == null) requireNotNull(identity.v2) else identity.encode()
