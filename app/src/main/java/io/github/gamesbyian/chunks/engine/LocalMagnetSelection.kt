package io.github.gamesbyian.chunks.engine

internal object LocalMagnetSelection {
    const val PROBLEM = "Check the magnet’s file selection. Use one valid list of file numbers or ranges."

    /**
     * Empty means no selection. Null means the supplied selection cannot be honored.
     * Store even overlapping ranges in at most one million bits until metadata arrives.
     */
    fun parse(magnet: String): java.util.BitSet? {
        if (!magnet.startsWith("magnet:?", ignoreCase = true) || magnet.length > 8192) return null
        val selected = java.util.BitSet()
        val value = try {
            val fields = magnet.substringAfter('?').split('&').filter {
                java.net.URLDecoder.decode(it.substringBefore('='), "UTF-8").equals("so", true)
            }
            if (fields.isEmpty()) return selected
            val field = fields.singleOrNull() ?: return null
            java.net.URLDecoder.decode(field.substringAfter('=', "").replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) { return null }
        val items = value.split(',')
        if (items.size > 256) return null
        val range = Regex("""([0-9]{1,6})(?:-([0-9]{1,6}))?""")
        for (item in items) {
            val match = range.matchEntire(item.trim()) ?: return null
            val first = match.groupValues[1].toInt()
            val last = match.groupValues[2].takeIf { it.isNotEmpty() }?.toInt() ?: first
            if (last < first || last - first > 100_000) return null
            selected.set(first, last + 1)
        }
        return selected
    }
}
