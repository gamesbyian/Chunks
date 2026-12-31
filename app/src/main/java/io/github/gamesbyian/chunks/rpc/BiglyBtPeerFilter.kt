package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.l10n.tr

/** O066: BiglyBT's own IP filter through XMWebUI's session settings. It loads a new address at once. */
internal class BiglyBtPeerFilter(private val rpc: BiglyBtRpc, private val current: () -> Boolean) : PeerFilterClient,
    TorrentClient by io.github.gamesbyian.chunks.media.InventoryReadClient(TorrentClientKind.BIGLYBT, read = { emptyList() }) {
    override val actionEnvironment get() = rpc.queueScope

    override suspend fun peerFilter(): ClientPeerFilter? = if (!current()) null else rpc.peerFilter()

    override suspend fun setPeerFilter(field: PeerFilterField, target: PeerFilterTarget) {
        val (key, value) = when {
            field == PeerFilterField.ON && target is PeerFilterTarget.Switch -> "blocklist-enabled" to target.on
            field == PeerFilterField.SOURCE && target is PeerFilterTarget.Source &&
                ClientPeerFilter.sourceProblem(target.value, file = false) == null -> "blocklist-url" to target.value
            else -> throw ClientRefusedException(tr("rpc.bigly_bt_peer_filter.biglybt_has_no_such_blocklist_setting",
                "BiglyBT has no such blocklist setting"))
        }
        rpc.setPeerFilter(key, value, current)
    }
}
