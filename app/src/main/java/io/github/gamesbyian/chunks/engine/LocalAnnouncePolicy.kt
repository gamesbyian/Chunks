package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.SettingsPack
import org.libtorrent4j.swig.settings_pack.bool_types

/** Session settings only. No tracker addresses, forced announces or per-transfer mutations. */
data class LocalAnnouncePolicy @JvmOverloads constructor(val allTiers: Boolean = false, val allTrackers: Boolean = false,
    val preferUdp: Boolean = true, val dhtFallback: Boolean = false,
    val dhtReadOnly: Boolean = false, val dhtPrivacyLookups: Boolean = false,
    val bootstrap: String = "") {
    init {
        require(bootstrap.length <= 175 && parseNodes(bootstrap.replace(',', '\n')) == bootstrap)
    }

    override fun toString() = "Local tracker policy (redacted)"

    internal fun applyAtStart(pack: SettingsPack) {
        applyTo(pack)
        if (bootstrap.isNotEmpty()) pack.dhtBootstrapNodes = bootstrap
    }

    internal val bits: Int get() = (if (allTiers) 1 else 0) + (if (allTrackers) 2 else 0) +
        (if (preferUdp) 4 else 0) + (if (dhtFallback) 8 else 0) +
        (if (dhtReadOnly) 16 else 0) + (if (dhtPrivacyLookups) 32 else 0)

    @JvmName("applyTo")
    internal fun applyTo(pack: SettingsPack) {
        pack.setBoolean(bool_types.announce_to_all_tiers.swigValue(), allTiers)
        pack.setBoolean(bool_types.announce_to_all_trackers.swigValue(), allTrackers)
        pack.setBoolean(bool_types.use_dht_as_fallback.swigValue(), dhtFallback)
        pack.setBoolean(bool_types.dht_read_only.swigValue(), dhtReadOnly)
        pack.setBoolean(bool_types.dht_privacy_lookups.swigValue(), dhtPrivacyLookups)
        pack.setBoolean(bool_types.prefer_udp_trackers.swigValue(), preferUdp)
    }

    companion object {
        /** One endpoint per line. No name resolution, imported contacts or stored peer addresses. */
        internal fun parseNodes(input: String): String? {
            if (input.length > 256 || ',' in input) return null
            val nodes = input.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (nodes.size > 8 || nodes.distinct().size != nodes.size) return null
            try {
                for (node in nodes) io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.bootstrapNode(node)
            } catch (_: IllegalArgumentException) { return null }
            return nodes.joinToString(",")
        }

        internal fun decode(bits: Int): LocalAnnouncePolicy {
            require(bits in 0..63)
            return LocalAnnouncePolicy(bits and 1 != 0, bits and 2 != 0, bits and 4 != 0, bits and 8 != 0,
                bits and 16 != 0, bits and 32 != 0)
        }

        @JvmName("read")
        internal fun read(pack: SettingsPack) = LocalAnnouncePolicy(
            pack.getBoolean(bool_types.announce_to_all_tiers.swigValue()),
            pack.getBoolean(bool_types.announce_to_all_trackers.swigValue()),
            pack.getBoolean(bool_types.prefer_udp_trackers.swigValue()),
            pack.getBoolean(bool_types.use_dht_as_fallback.swigValue()),
            pack.getBoolean(bool_types.dht_read_only.swigValue()),
            pack.getBoolean(bool_types.dht_privacy_lookups.swigValue()))
    }
}
