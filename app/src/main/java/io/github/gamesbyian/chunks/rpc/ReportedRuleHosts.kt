package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.seeding.TrackerHosts
import org.json.JSONArray
import java.net.URLDecoder

/** Host names only. Missing, malformed and oversized reports cannot prove a non-match. */
internal object ReportedRuleHosts {
    private const val MAX = 64

    fun aria(tiers: JSONArray?): List<String>? {
        if (tiers == null || tiers.length() !in 1..MAX) return null
        val hosts = mutableListOf<String>()
        repeat(tiers.length()) { index ->
            val tier = tiers.optJSONArray(index) ?: return null
            if (tier.length() !in 1..(MAX - hosts.size)) return null
            repeat(tier.length()) {
                val url = tier.opt(it) as? String ?: return null
                if (url.length > 4096) return null
                hosts += TrackerHosts.host(url) ?: return null
            }
        }
        return hosts.distinct()
    }

    /** Only after publicV1 has validated the topic and query. XMWebUI's trackers also contain DHT status. */
    fun bigly(magnet: String): List<String>? {
        val fields = magnet.split('&').filter { it.startsWith("tr=") }
        if (fields.size !in 1..MAX) return null
        return fields.map {
            val url = try { URLDecoder.decode(it.substring(3), "UTF-8") }
            catch (_: IllegalArgumentException) { return null }
            TrackerHosts.host(url) ?: return null
        }.distinct()
    }
}
