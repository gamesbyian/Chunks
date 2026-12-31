package io.github.gamesbyian.chunks

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
import org.junit.Assert.*
import org.junit.Test

/** Exercise the actual production route selector and TCP guard without WAN traffic. */
class PinnedTorrentLinkTransportTest {
    private val publicIp = InetAddress.getByName("207.241.224.2")
    private val otherPublic = InetAddress.getByName("104.21.33.39")
    private val privateIp = InetAddress.getByName("127.0.0.1")
    private val uri = URI("https://torrent.example:8443/get?token=privateFixture")

    @Test fun declaredResponseLengthStillRequiresExactBytesAndEof() {
        val bytes = ByteArray(20_000) { it.toByte() }
        fun hop(length: Long) = object : TorrentLinkHop {
            override val status = 200
            override val contentLength = length
            override fun header(name: String) = null
            override fun body() = bytes.inputStream()
            override fun close() = Unit
        }
        assertArrayEquals(bytes, hop(bytes.size.toLong()).requireCompleteBody(bytes.size) { true })
        assertArrayEquals(bytes, hop(-1).requireCompleteBody(bytes.size) { true })
        assertFalse(assertThrows(IncompletePinnedBody::class.java) {
            hop(bytes.size - 1L).requireCompleteBody(bytes.size) { true }
        }.exceedsLimit)
        assertTrue(assertThrows(IncompletePinnedBody::class.java) {
            hop(bytes.size - 1L).requireCompleteBody(bytes.size - 1) { true }
        }.exceedsLimit)
        assertNull(hop(bytes.size + 1L).readCompleteBody(bytes.size + 1) { true })
        var currentChecks = 0
        assertNull(hop(bytes.size.toLong()).readCompleteBody(bytes.size) { ++currentChecks < 3 })
    }

    @Test fun actualOkHttpConnectionUsesTheSingleValidatedDnsSnapshot() {
        val attempted = mutableListOf<InetSocketAddress>()
        var resolutions = 0
        val transport = PinnedTorrentLinkTransport(proxies = { listOf(Proxy.NO_PROXY) },
            beforeConnect = {
                attempted += it
                // Stop BEFORE the actual TCP connect; no public WAN traffic.
                throw IOException("offline test witness")
            })
        val fetcher = TorrentLinkFetcher(resolve = {
            resolutions++
            if (resolutions == 1) listOf(publicIp) else listOf(privateIp)
        }, transport = transport)
        val result = fetcher.fetch(TorrentLinkCheck.inspect(uri.toString()) as TorrentLinkCheck.Fetchable)
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.OFFLINE), result)
        assertEquals("No second DNS lookup can replace the validated answer", 1, resolutions)
        assertEquals(listOf(InetSocketAddress(publicIp, 8443)), attempted)
    }

    @Test fun correctFrozenPortReachesGuardedConnectWhileSocketPortIsStillZero() {
        val attempted = mutableListOf<InetSocketAddress>()
        val endpoint = InetSocketAddress(publicIp, 8443)
        PinnedTorrentSocketFactory(setOf(publicIp), endpoint.port) {
            attempted += it
            throw IOException("offline test witness")
        }.createSocket().use { socket ->
            assertEquals(0, socket.port)
            val error = assertThrows(IOException::class.java) { socket.connect(endpoint, 500) }
            assertEquals("offline test witness", error.message)
            assertFalse(socket.isConnected)
        }
        assertEquals(listOf(endpoint), attempted)
    }

    @Test fun socketRejectsUnresolvedUnpinnedWrongPortAndPrivateEndpointsBeforeConnect() {
        val attempted = mutableListOf<InetSocketAddress>()
        ServerSocket(0, 1, privateIp).use { canary ->
            canary.soTimeout = 100
            val factory = PinnedTorrentSocketFactory(setOf(publicIp, privateIp), canary.localPort) {
                attempted += it
                throw IOException("offline test witness")
            }
            val refused = listOf(
                InetSocketAddress.createUnresolved("torrent.example", canary.localPort),
                InetSocketAddress(otherPublic, canary.localPort),
                InetSocketAddress(publicIp, if (canary.localPort == 443) 444 else 443),
                InetSocketAddress(privateIp, canary.localPort)
            )
            refused.forEach { endpoint ->
                factory.createSocket().use { socket ->
                    val error = assertThrows(TorrentLinkTransportRefusal::class.java) {
                        socket.connect(endpoint, 500)
                    }
                    assertEquals(TorrentLinkResult.LOCAL_NETWORK, error.reason)
                    assertFalse(socket.isConnected)
                }
            }
            assertTrue(attempted.isEmpty())
            assertThrows(SocketTimeoutException::class.java) { canary.accept().close() }
        }
    }

    @Test fun configuredProxyAndMixedDnsAreRefusedBeforeAnyConnection() {
        var connects = 0
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(privateIp, 8888))
        val transport = PinnedTorrentLinkTransport(proxies = { listOf(proxy, Proxy.NO_PROXY) },
            beforeConnect = { connects++ })
        val link = TorrentLinkCheck.inspect(uri.toString()) as TorrentLinkCheck.Fetchable
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.PROXY),
            TorrentLinkFetcher(resolve = { listOf(publicIp) }, transport = transport).fetch(link))
        assertEquals(TorrentLinkResult.Refused(TorrentLinkResult.LOCAL_NETWORK),
            TorrentLinkFetcher(resolve = { listOf(publicIp, privateIp) }, transport = transport).fetch(link))
        assertEquals(0, connects)
    }

    @Test fun revocationAfterRequestConstructionRefusesAnAuthenticatedGetBeforeTcp() {
        var current = true
        val transport = PinnedTorrentLinkTransport(proxies = { listOf(Proxy.NO_PROXY) },
            beforeConnect = { fail("A revoked source cannot open a connection") }, observe = { current = false })
        val refused = assertThrows(TorrentLinkTransportRefusal::class.java) {
            transport.getSigned(uri, listOf(publicIp), 500, mapOf("Authorization" to "Bearer fixture")) { current }.close()
        }
        assertFalse(current)
        assertEquals(SOURCE_AUTHORITY_CHANGED, refused.reason)
    }

    @Test fun inspectionDoesNotSendCredentialsAfterRevocation() {
        var allowed = true
        val transport = PinnedTorrentLinkTransport(proxies = { listOf(Proxy.NO_PROXY) },
            beforeConnect = { fail("Revoked inspection connected") }, observe = {
                assertEquals("PROPFIND", it.method)
                allowed = false
            })
        val refused = assertThrows(TorrentLinkTransportRefusal::class.java) {
            transport.inspectDavCollection(uri, listOf(publicIp), 500, "Basic fixture") { allowed }.close()
        }
        assertEquals(SOURCE_AUTHORITY_CHANGED, refused.reason)
    }

    @Test fun webDavBodyReportsSubmittedBytesAndStopsAtWithdrawal() {
        val bytes = ByteArray(524291) { it.toByte() }
        for (withdraw in listOf(true, false)) {
            var current = true
            val progress = mutableListOf<Long>()
            val sink = okio.Buffer()
            val transport = PinnedTorrentLinkTransport(proxies = { listOf(Proxy.NO_PROXY) },
                beforeConnect = { fail("Body test must not connect") }, observe = { request ->
                    val body = requireNotNull(request.body)
                    assertTrue(body.isOneShot())
                    assertEquals(bytes.size.toLong(), body.contentLength())
                    body.writeTo(sink)
                    current = false
                })
            assertThrows(IOException::class.java) {
                transport.createDavObject(URI("https://dav.example/collection/copy.bin"), listOf(publicIp), 500,
                    "Basic fixture", bytes, { count ->
                        progress += count
                        if (withdraw) current = false
                    }) { current }.close()
            }
            assertEquals(if (withdraw) listOf(262144L) else listOf(262144L, 524288L, bytes.size.toLong()), progress)
            assertTrue(sink.readByteArray().contentEquals(bytes.copyOf(progress.last().toInt())))
        }
    }

    @Test fun aStreamedWebDavBodySendsExactlyTheDeclaredBytesOrFails() {
        val bytes = ByteArray(524291) { it.toByte() }
        for ((declared, withdraw) in listOf(bytes.size.toLong() to false, bytes.size + 1L to false,
            bytes.size.toLong() to true)) {
            var current = true
            val progress = mutableListOf<Long>()
            val sink = okio.Buffer()
            var failure: String? = null
            val transport = PinnedTorrentLinkTransport(proxies = { listOf(Proxy.NO_PROXY) },
                beforeConnect = { fail("Body test must not connect") }, observe = { request ->
                    val body = requireNotNull(request.body)
                    assertTrue(body.isOneShot())
                    assertEquals("*", request.header("If-None-Match"))
                    assertEquals(declared, body.contentLength())
                    failure = runCatching { body.writeTo(sink) }.exceptionOrNull()?.message
                    current = false
                })
            assertThrows(IOException::class.java) {
                transport.createDavStream(URI("https://dav.example/collection/copy.bin"), listOf(publicIp), 500,
                    "Basic fixture", declared, bytes.inputStream(), { count ->
                        progress += count
                        if (withdraw) current = false
                    }) { current }.close()
            }
            assertEquals(when {
                withdraw -> "Delivery review expired"
                declared > bytes.size -> "The source ended early"
                else -> null
            }, failure)
            assertTrue(sink.readByteArray().contentEquals(bytes.copyOf(progress.last().toInt())))
        }
    }

    @Test fun aFolderDeliveryCommandIsOneExactRequestAndNothingElseIsAccepted() {
        val seen = mutableListOf<String>()
        val transport = PinnedTorrentLinkTransport(proxies = { listOf(Proxy.NO_PROXY) },
            beforeConnect = { fail("Must not connect") }, observe = { request ->
                seen += "${request.method} ${request.url.encodedPath} ${request.header("Overwrite")}"
                throw IOException("offline test witness")
            })
        val address = URI("https://dav.example/collection/a%20b/.chunks-1.part")
        for (method in listOf("MKCOL", "MOVE", "DELETE", "PROPFIND", "PUT", "COPY")) runCatching {
            transport.davCommand(address, listOf(publicIp), 500, "Basic fixture", method,
                if (method == "MOVE") mapOf("Overwrite" to "F") else emptyMap()) { true }.close()
        }
        assertEquals(listOf("MKCOL", "MOVE", "DELETE", "PROPFIND").map {
            "$it /collection/a%20b/.chunks-1.part ${if (it == "MOVE") "F" else "null"}" }, seen)
    }

    @Test fun webDavRevocationAfterRequestConstructionPreventsTcpAndAnyPut() {
        var current = true
        var connects = 0
        val destination = URI("https://dav.example/collection/copy.bin")
        val transport = PinnedTorrentLinkTransport(proxies = { listOf(Proxy.NO_PROXY) },
            beforeConnect = { connects++ }, observe = { request ->
                assertEquals("PUT", request.method)
                assertEquals(destination.toASCIIString(), request.url.toString())
                assertEquals("*", request.header("If-None-Match"))
                assertEquals("Basic fixture", request.header("Authorization"))
                assertTrue(requireNotNull(request.body).isOneShot())
                current = false
            })
        assertThrows(IOException::class.java) {
            transport.createDavObject(destination, listOf(publicIp), 500, "Basic fixture", byteArrayOf(1)) { current }.close()
        }
        assertFalse(current)
        assertEquals(0, connects)
    }

    @Test fun signedPathNormalizationIsRefusedBeforeTcp() {
        val transport = PinnedTorrentLinkTransport(proxies = { listOf(Proxy.NO_PROXY) },
            beforeConnect = { fail("No socket before exact path admission") })
        val changed = URI("https://torrent.example/signed/../get?token=privateFixture")
        val error = assertThrows(TorrentLinkTransportRefusal::class.java) {
            transport.get(changed, listOf(publicIp), 500).close()
        }
        assertEquals(TorrentLinkResult.UNEXPECTED, error.reason)
        assertFalse(error.message.orEmpty().contains("privateFixture"))
    }
}
