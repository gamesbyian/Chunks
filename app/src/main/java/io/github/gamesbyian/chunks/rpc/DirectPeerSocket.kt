package io.github.gamesbyian.chunks.rpc

import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.SocketChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

/** One direct connection for an explicitly requested peer observation. The deadline covers connect and read. */
internal suspend fun <T : Any> withDirectPeerSocket(
    address: InetAddress, port: Int, timeoutMillis: Int, observe: (SocketChannel) -> T
): T? = withTimeoutOrNull(timeoutMillis.toLong()) {
    runInterruptible(Dispatchers.IO) {
        SocketChannel.open().use { channel ->
            channel.connect(InetSocketAddress(address, port))
            observe(channel)
        }
    }
}
