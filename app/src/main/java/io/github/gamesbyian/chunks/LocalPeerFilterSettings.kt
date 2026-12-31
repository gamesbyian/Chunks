package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.InitialLocalPeerFilter
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine

/** Orders saved peer-filter edits and expiry against their exact native readbacks. */
internal object LocalPeerFilterSettings {
    val updates = Any()

    fun start(engine: LocalTorrentEngine, context: Context, now: Long) = synchronized(updates) {
        engine.startWithPeerFilter(InitialLocalPeerFilter(
            blocked = LocalPeerBlockStore(context).active(now).keys,
            allowed = LocalPeerAllowStore(context).read(),
            blocklist = LocalBlocklistStore(context).read()?.first
        ))
    }
}
