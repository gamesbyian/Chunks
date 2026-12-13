package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.SettingsPack
import org.libtorrent4j.swig.settings_pack.bool_types

/** Session settings only. No tracker addresses, forced announces or per-transfer mutations. */
data class LocalAnnouncePolicy(val allTiers: Boolean = false, val allTrackers: Boolean = false,
    val preferUdp: Boolean = true, val dhtFallback: Boolean = false,
    val dhtReadOnly: Boolean = false, val dhtPrivacyLookups: Boolean = false) {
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
