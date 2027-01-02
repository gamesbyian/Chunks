package io.github.gamesbyian.chunks

import android.content.Context
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Network
import android.util.AtomicFile
import io.github.gamesbyian.chunks.model.NumericAddress
import io.github.gamesbyian.chunks.storage.readBoundedRecord
import io.github.gamesbyian.chunks.storage.writeVerifiedRecord
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI

/** A Wake request sends one packet. The only destination is the reviewed, current subnet's directed broadcast. */
internal object ClientWake {
    private val hardwareAddress = Regex("[0-9A-Fa-f]{2}([:-])[0-9A-Fa-f]{2}(?:\\1[0-9A-Fa-f]{2}){4}")
    private val profileKey = Regex("[A-Za-z0-9_-]{1,128}")
    internal data class Saved(val address: String, val subnet: String)
    internal data class Path(val network: Network, val source: Inet4Address, val subnet: IpPrefix, val destination: Inet4Address)

    /** The host's unicast Ethernet address, never a broadcast or multicast address. */
    fun mac(value: String): ByteArray? {
        val text = value.trim()
        if (!hardwareAddress.matches(text)) return null
        val bytes = text.split(':', '-').map { it.toInt(16).toByte() }.toByteArray()
        return bytes.takeIf { it[0].toInt() and 1 == 0 && it.any { byte -> byte != 0.toByte() } }
    }

    fun packet(mac: ByteArray): ByteArray {
        require(mac.size == 6)
        return ByteArray(102) { i -> if (i < 6) (-1).toByte() else mac[(i - 6) % 6] }
    }

    fun localHost(endpoint: String): Inet4Address? {
        val uri = try { URI(endpoint) } catch (_: java.net.URISyntaxException) { return null }
        val host = uri.host?.let { NumericAddress.parse(it) }
        return (host as? Inet4Address)?.takeIf { it.isSiteLocalAddress && uri.rawUserInfo == null }
    }

    fun broadcast(subnet: IpPrefix): Inet4Address? {
        val first = subnet.address as? Inet4Address ?: return null
        if (subnet.prefixLength !in 16..30 || !first.isSiteLocalAddress) return null
        val bits = NumericAddress.ipv4Bits(requireNotNull(first.hostAddress)) ?: return null
        val destination = bits or ((1L shl (32 - subnet.prefixLength)) - 1L)
        return InetAddress.getByAddress(ByteArray(4) { i -> (destination shr ((3 - i) * 8)).toByte() }) as Inet4Address
    }

    fun path(context: Context, host: Inet4Address): Path? {
        if (!context.canAccessLocalNetwork()) return null
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val current = manager.currentDirectLan() ?: return null
        return manager.getLinkProperties(current)?.linkAddresses.orEmpty().mapNotNull { link ->
            val source = link.address as? Inet4Address ?: return@mapNotNull null
            val subnet = IpPrefix(source, link.prefixLength)
            val broadcast = broadcast(subnet) ?: return@mapNotNull null
            if (!subnet.contains(host) || host == subnet.address || host == broadcast || host == source) return@mapNotNull null
            Path(current, source, subnet, broadcast)
        }.distinct().singleOrNull()
    }

    /** No retries and no fallback to a global broadcast or another interface. */
    fun send(context: Context, host: Inet4Address, settings: Saved, authorized: () -> Boolean): Boolean {
        val bytes = mac(settings.address)?.let(::packet) ?: return false
        val target = path(context, host)?.takeIf { it.subnet.toString() == settings.subnet } ?: return false
        if (!authorized()) return false
        DatagramSocket(null).use { socket ->
            target.network.bindSocket(socket)
            socket.bind(InetSocketAddress(target.source, 0))
            socket.broadcast = true
            if (!authorized() || path(context, host) != target) return false
            socket.send(DatagramPacket(bytes, bytes.size, target.destination, 9))
        }
        return true
    }

    private fun record(context: Context, profileId: String): AtomicFile? = profileId.takeIf(profileKey::matches)
        ?.let { AtomicFile(File(context.filesDir, "wake-$it")) }

    fun load(context: Context, profileId: String): Saved? = runCatching {
        val parts = record(context, profileId)?.readBoundedRecord(96)?.decodeToString()?.split('\n')
        parts?.takeIf { it.size == 2 && mac(it[0]) != null }?.let { Saved(it[0], it[1]) }
    }.getOrNull()

    fun save(context: Context, profileId: String, value: Saved?): Boolean = runCatching {
        val file = record(context, profileId) ?: return false
        if (value == null && !file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists() &&
            !File(file.baseFile.path + ".new").exists()) return true
        file.writeVerifiedRecord((value?.let { "${it.address}\n${it.subnet}" } ?: "off").encodeToByteArray())
        true
    }.getOrDefault(false)
}
