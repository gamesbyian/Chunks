package io.github.gamesbyian.chunks.rpc

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.InetAddress
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/**
 * Synthetic loopback HTTP RPC gateway. No server credentials, real torrents,
 * or destructive network commands are used in public CI.
 */
class RTorrentRemoteFixtureTest {
    private data class Reply(val code: Int, val xml: String)

    private class Fixture(handler: (String, String?) -> Reply) : AutoCloseable {
        private val server = HttpServer.create(
            InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        val methods: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val endpoint: String get() = "http://127.0.0.1:${server.address.port}/RPC2"

        init {
            server.createContext("/RPC2") { exchange ->
                val rpcBody = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
                methods.add(rpcBody)
                val reply = handler(rpcBody, exchange.requestHeaders.getFirst("Authorization"))
                val bytes = reply.xml.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.set("Content-Type", "text/xml")
                if (reply.code == 401) exchange.responseHeaders.set("WWW-Authenticate", """Basic realm="Chunks fixture" """)
                exchange.sendResponseHeaders(reply.code, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
        }

        override fun close() = server.stop(0)
    }

    private fun result(value: String): String =
        "<methodResponse><params><param><value>$value</value></param></params></methodResponse>"

    private fun fault(code: Int, message: String): String =
        """<methodResponse><fault><value><struct>
           <member><name>faultCode</name><value><int>$code</int></value></member>
           <member><name>faultString</name><value><string>$message</string></value></member>
        </struct></value></fault></methodResponse>"""

    @Test fun cancellingInventoryJoinsTheHeldResponseBeforeTheServerReleasesIt() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempts = AtomicInteger()
        val receipt = AtomicReference<List<RemoteTransfer>>()
        Fixture { _, _ ->
            attempts.incrementAndGet()
            entered.countDown()
            release.await(15, TimeUnit.SECONDS)
            Reply(200, result("<array><data></data></array>"))
        }.use { fixture ->
            val remote = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
            try {
                val inventory = launch(kotlinx.coroutines.Dispatchers.IO) {
                    receipt.set(remote.listTransfersWithMetadata())
                }
                assertTrue("inventory request arrived", entered.await(5, TimeUnit.SECONDS))
                withTimeout(2_000) { inventory.cancelAndJoin() }
                assertEquals("the cancelled socket worker has retired", 0, ClientRpcHttp.inFlight)
                assertNull(receipt.get())
                assertEquals("the stopped read was not replayed", 1, attempts.get())
            } finally {
                release.countDown()
            }
        }
    }

    @Test fun uploadSlotDefaultRequiresFreshPositiveReadAndOneAuthenticatedWrite() = runBlocking {
        val upCap = java.util.concurrent.atomic.AtomicLong(0)
        val downCap = java.util.concurrent.atomic.AtomicLong(0)
        val rate = java.util.concurrent.atomic.AtomicLong(27648)
        val uploadFloor = java.util.concurrent.atomic.AtomicLong(0)
        val downloadFloor = java.util.concurrent.atomic.AtomicLong(0)
        val slots = java.util.concurrent.atomic.AtomicLong(50)
        val setter = "<methodName>throttle.max_uploads.set</methodName>"
        val downloads = java.util.concurrent.atomic.AtomicLong(50)
        val downloadSetter = "<methodName>throttle.max_downloads.set</methodName>"
        val seed = java.util.concurrent.atomic.AtomicLong(-1)
        val minimum = java.util.concurrent.atomic.AtomicLong(100)
        val seedMinimum = java.util.concurrent.atomic.AtomicLong(-1)
        val seedSetter = "<methodName>throttle.max_peers.seed.set</methodName>"
        Fixture { request, auth ->
            when {
                auth == null -> Reply(401, "Credentials required")
                "system.client_version" in request -> Reply(200, result("<string>0.9.8</string>"))
                "<methodName>throttle.max_uploads.global.set</methodName>" in request ||
                    "<methodName>throttle.max_downloads.global.set</methodName>" in request -> {
                    val ceiling = if ("throttle.max_uploads.global.set" in request) upCap else downCap
                    ceiling.set(when {
                        "<i8>7</i8>" in request -> 7L
                        "<i8>0</i8>" in request -> 0L
                        else -> error("Unexpected slot ceiling")
                    })
                    Reply(200, result("<int>0</int>"))
                }
                "<methodName>throttle.min_uploads.set</methodName>" in request ||
                    "<methodName>throttle.min_downloads.set</methodName>" in request -> {
                    val floor = if ("throttle.min_uploads.set" in request) uploadFloor else downloadFloor
                    floor.set(when {
                        "<i8>0</i8>" in request -> 0L
                        "<i8>4</i8>" in request -> 4L
                        else -> error("Unexpected slot minimum")
                    })
                    Reply(200, result("<int>0</int>"))
                }
                "<methodName>throttle.min_peers.normal.set</methodName>" in request -> {
                    minimum.set(if ("<i8>17</i8>" in request) 17L else 100L)
                    Reply(200, result("<int>0</int>"))
                }
                "<methodName>throttle.min_peers.seed.set</methodName>" in request -> {
                    seedMinimum.set(when {
                        "<i8>37</i8>" in request -> 37L
                        "<i8>-1</i8>" in request -> -1L
                        else -> error("Unexpected seed minimum")
                    })
                    Reply(200, result("<int>0</int>"))
                }
                seedSetter in request -> {
                    seed.set(when {
                        "<i8>151</i8>" in request -> 151L
                        "<i8>-1</i8>" in request -> -1L
                        else -> error("Unexpected seed cap")
                    })
                    Reply(200, result("<int>0</int>"))
                }
                downloadSetter in request && "<i8>12</i8>" in request -> {
                    downloads.set(12)
                    Reply(200, result("<int>0</int>"))
                }
                setter in request && "<i8>7</i8>" in request -> {
                    slots.set(7)
                    Reply(200, result("<int>0</int>"))
                }
                "system.multicall" in request && "throttle.max_uploads" in request && "throttle.max_downloads" in request -> {
                    val rows = listOf("<int>1</int>", "<int>200</int>", "<string>6881-6999</string>",
                        "<int>${slots.get()}</int>", "<int>${downloads.get()}</int>",
                        "<int>${seed.get()}</int>", "<int>${seedMinimum.get()}</int>", "<int>${minimum.get()}</int>",
                        "<int>${uploadFloor.get()}</int>", "<int>${downloadFloor.get()}</int>",
                        "<int>${upCap.get()}</int>", "<int>${downCap.get()}</int>",
                        "<int>${rate.get()}</int>", "<int>0</int>").joinToString("") {
                        "<value><array><data><value>$it</value></data></array></value>"
                    }
                    Reply(200, result("<array><data>$rows</data></array>"))
                }
                else -> Reply(200, fault(404, "Unexpected RPC method"))
            }
        }.use { fixture ->
            val client = RTorrentClientAdapter(RTorrentRemote(RemoteCredentials(fixture.endpoint, "demo", "fixture-secret")))
            val editor = ClientNetworkEditor(client, 1, 0)
            val field = NetworkField.UPLOAD_SLOTS_PER_TORRENT
            val target = NetworkTarget.Count(7)
            val initial = requireNotNull(client.nativeNetwork())
            assertEquals(50L, initial.uploadSlotsPerTorrent?.count)
            slots.set(0)
            val unavailable = requireNotNull(client.nativeNetwork())
            assertNull(unavailable.uploadSlotsPerTorrent)
            assertEquals(200L, unavailable.peersPerTorrent?.count)
            assertTrue(editor.apply(unavailable, field, target) is SettingEditOutcome.Refused)
            assertTrue(editor.apply(initial, field, target) is SettingEditOutcome.ChangedSinceReview)
            assertFalse(fixture.methods.any { setter in it })
            slots.set(50)
            assertTrue(editor.apply(initial, field, target) is SettingEditOutcome.Verified)
            val downloadField = NetworkField.DOWNLOAD_SLOTS_PER_TORRENT
            val count = NetworkTarget.Count(12)
            assertTrue(editor.apply(initial, downloadField, count) is SettingEditOutcome.ChangedSinceReview)
            assertTrue(editor.apply(requireNotNull(client.nativeNetwork()), downloadField, count) is SettingEditOutcome.Verified)
            assertEquals(7L, slots.get())
            assertEquals(1, fixture.methods.count { downloadSetter in it })
            val live = requireNotNull(client.nativeNetwork())
            for ((floor, cap) in listOf(NetworkField.MIN_UPLOAD_SLOTS to field,
                    NetworkField.MIN_DOWNLOAD_SLOTS to downloadField)) {
                assertTrue(editor.apply(live, floor, NetworkTarget.Count(13)) is SettingEditOutcome.Refused)
                assertTrue(editor.apply(live, floor, NetworkTarget.Count(4)) is SettingEditOutcome.Verified)
                val updated = requireNotNull(client.nativeNetwork())
                assertTrue(editor.apply(updated, cap, NetworkTarget.Count(3)) is SettingEditOutcome.Refused)
                assertTrue(editor.apply(live, floor, NetworkTarget.Count(5)) is SettingEditOutcome.ChangedSinceReview)
                assertTrue(editor.apply(updated, floor, NetworkTarget.Count(0)) is SettingEditOutcome.Verified)
                assertEquals(live, client.nativeNetwork())
            }
            for (ceiling in listOf(NetworkField.GLOBAL_UPLOAD_CEILING, NetworkField.GLOBAL_DOWNLOAD_CEILING)) {
                assertTrue(editor.apply(live, ceiling, NetworkTarget.Unlimited) is SettingEditOutcome.Refused)
                rate.incrementAndGet()
                assertNull(requireNotNull(client.nativeNetwork()).slotRatesKiB)
                assertTrue(editor.apply(live, ceiling, NetworkTarget.Count(7)) is SettingEditOutcome.ChangedSinceReview)
                rate.decrementAndGet()
                assertTrue(editor.apply(live, ceiling, NetworkTarget.Count(7)) is SettingEditOutcome.Verified)
                val updated = requireNotNull(client.nativeNetwork())
                assertTrue(editor.apply(updated, ceiling, NetworkTarget.Count(0)) is SettingEditOutcome.Verified)
                assertEquals(live, client.nativeNetwork())
            }
            assertEquals(4, fixture.methods.count { ".global.set</methodName>" in it })
            uploadFloor.set(-1)
            val invalid = requireNotNull(client.nativeNetwork())
            assertNull(invalid.minimumUploadSlots)
            assertNull(invalid.uploadSlotsPerTorrent)
            assertEquals(live.downloadSlotsPerTorrent, invalid.downloadSlotsPerTorrent)
            uploadFloor.set(0)
            val seedField = NetworkField.SEED_PEERS
            assertEquals(-1L, live.seedPeerLimit)
            assertEquals(100L, live.seedPeerMinimum)
            assertTrue(editor.apply(live, seedField, NetworkTarget.Unlimited) is SettingEditOutcome.Refused)
            assertTrue(editor.apply(live, seedField, NetworkTarget.Count(99)) is SettingEditOutcome.Refused)
            assertTrue(editor.apply(live, seedField, NetworkTarget.Count(151)) is SettingEditOutcome.Verified)
            assertTrue(editor.apply(live, seedField, NetworkTarget.Count(152)) is SettingEditOutcome.ChangedSinceReview)
            assertTrue(editor.apply(requireNotNull(client.nativeNetwork()), seedField, NetworkTarget.Inherit)
                is SettingEditOutcome.Verified)
            assertEquals(live, client.nativeNetwork())
            val min = NetworkField.NORMAL_MINIMUM
            assertTrue(editor.apply(live, min, NetworkTarget.Count(201)) is SettingEditOutcome.Refused)
            assertTrue(editor.apply(live, NetworkField.PEERS_PER_TORRENT, NetworkTarget.Count(99)) is SettingEditOutcome.Refused)
            assertTrue(editor.apply(live, min, NetworkTarget.Count(17)) is SettingEditOutcome.Verified)
            val reduced = requireNotNull(client.nativeNetwork())
            assertEquals(17L, reduced.seedPeerMinimum)
            assertTrue(editor.apply(live, min, NetworkTarget.Count(19)) is SettingEditOutcome.ChangedSinceReview)
            assertTrue(editor.apply(reduced, min, NetworkTarget.Count(100)) is SettingEditOutcome.Verified)
            assertEquals(live, client.nativeNetwork())
            val seedMin = NetworkField.SEED_MINIMUM
            assertTrue(editor.apply(live, seedMin, NetworkTarget.Count(201)) is SettingEditOutcome.Refused)
            assertTrue(editor.apply(live, seedMin, NetworkTarget.Count(37)) is SettingEditOutcome.Verified)
            val explicit = requireNotNull(client.nativeNetwork())
            assertEquals(live.copy(seedInheritsMinimum = false, seedPeerMinimum = 37L), explicit)
            assertTrue(editor.apply(live, seedMin, NetworkTarget.Count(40)) is SettingEditOutcome.ChangedSinceReview)
            assertTrue(editor.apply(explicit, seedMin, NetworkTarget.Inherit) is SettingEditOutcome.Verified)
            assertEquals(live, client.nativeNetwork())
            assertEquals(2, fixture.methods.count { "throttle.min_peers.seed.set" in it })
            assertEquals(2, fixture.methods.count { seedSetter in it })
            assertEquals(1, fixture.methods.count { setter in it })
        }
    }

    @Test fun readOnlyListingThroughAuthenticatedGateway() = runBlocking {
        val expectedAuth = "Basic " + Base64.getEncoder()
            .encodeToString("demo:fixture-secret".toByteArray(Charsets.UTF_8))
        var sawAuth = false
        Fixture { request, authorization ->
            if (authorization == null) Reply(401, "Credentials required")
            else {
                sawAuth = authorization == expectedAuth
                when {
                request.contains("<methodName>system.client_version</methodName>") ->
                    Reply(200, result("<string>0.9.8</string>"))
                request.contains("<methodName>d.multicall2</methodName>") ->
                    Reply(200, result("""<array><data><value><array><data>
                      <value><string>AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA</string></value>
                      <value><string>Star Trek</string></value>
                      <value><i8>100</i8></value>
                      <value><i8>70</i8></value>
                      <value><int>1</int></value>
                      <value><string>/test/tv</string></value>
                      <value><i8>2048</i8></value>
                      <value><i8>1024</i8></value>
                      <value><i8>1500</i8></value>
                    </data></array></value></data></array>"""))
                else -> Reply(200, fault(404, "Unexpected RPC method"))
                }
            }
        }.use { fixture ->
            val remote = RTorrentRemote(RemoteCredentials(fixture.endpoint, "demo", "fixture-secret"))
            assertEquals("0.9.8", remote.version())
            val listed = remote.listTransfers()
            assertEquals(1, listed.size)
            assertEquals("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", listed.single().hash)
            assertEquals("/test/tv", listed.single().directory)
            assertEquals(0.7f, listed.single().fractionComplete, 0.0001f)
            assertEquals(2048L, listed.single().downBytesPerSecond)
            assertEquals(1500L, listed.single().ratioThousandths)
            assertTrue(sawAuth)
            assertTrue(fixture.methods.all { it.contains("system.client_version") || it.contains("d.multicall2") })
        }
    }

    @Test fun exactClientReadUsesOnlyTheReviewedJobAndRejectsMismatchedRows() = runBlocking<Unit> {
        val hash = "a".repeat(40)
        var observedHash = hash
        var faultCode: Int? = null
        Fixture { request, _ ->
            when {
                request.contains("<methodName>download_list</methodName>") ->
                    Reply(200, result("<array><data><value><string>$hash</string></value></data></array>"))
                request.contains("<methodName>d.hash</methodName>") ->
                    Reply(200, result("<string>$hash</string>"))
                request.contains("<methodName>d.is_multi_file</methodName>") ->
                    Reply(200, result("<int>1</int>"))
                request.contains("<methodName>system.multicall</methodName>") -> {
                    val failed = faultCode
                    if (failed != null) {
                        Reply(200, fault(failed, "Method not allowed for this account"))
                    } else {
                        val fields = listOf("<string>$observedHash</string>", "<string>Selected job</string>",
                            "<i8>100</i8>", "<i8>70</i8>", "<int>0</int>", "<string>/data/Selected job</string>",
                            "<i8>0</i8>", "<i8>0</i8>", "<i8>0</i8>")
                        val reply = fields.joinToString("") { "<value><array><data><value>$it</value></data></array></value>" }
                        Reply(200, result("<array><data>$reply</data></array>"))
                    }
                }
                else -> Reply(200, fault(404, "Unexpected RPC method"))
            }
        }.use { fixture ->
            val remote = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
            assertEquals(hash, remote.listTransfersPaged("main").single().hash)
            fixture.methods.clear()
            val client = RTorrentClientAdapter(remote)
            val loaded = requireNotNull(client.torrent(hash))
            assertEquals(hash, loaded.hash)
            assertEquals("/data", loaded.downloadDirectory)
            assertEquals(5, fixture.methods.size)
            assertTrue(fixture.methods.all { "<string>$hash</string>" in it })

            fixture.methods.clear()
            observedHash = "b".repeat(40)
            assertThrows(IllegalStateException::class.java) { runBlocking { client.torrent(hash) } }
            assertEquals(2, fixture.methods.size)

            fixture.methods.clear()
            faultCode = -507
            assertThrows(RpcFault::class.java) { runBlocking { client.torrent(hash) } }
            assertEquals(2, fixture.methods.size)
        }
    }

    @Test fun exactClientReadFindsHiddenJobAndRejectsIncompleteSession() = runBlocking<Unit> {
        val hash = "a".repeat(40)
        var filteredDefault = false
        val row = """<array><data><value><array><data>
            <value><string>$hash</string></value>
            <value><string>Hidden fixture</string></value>
            <value><i8>100</i8></value>
            <value><i8>70</i8></value>
            <value><int>0</int></value>
            <value><string>/data</string></value>
            <value><i8>0</i8></value>
            <value><i8>0</i8></value>
            <value><i8>0</i8></value>
        </data></array></value></data></array>"""
        Fixture { request, _ ->
            when {
                request.contains("<methodName>d.hash</methodName>") ->
                    Reply(200, result("<string>$hash</string>"))
                request.contains("<methodName>d.is_multi_file</methodName>") ->
                    Reply(200, result("<int>0</int>"))
                request.contains("<methodName>view.size_not_visible</methodName>") ->
                    Reply(200, result("<int>${if (filteredDefault) 1 else 0}</int>"))
                request.contains("<methodName>d.multicall2</methodName>") &&
                    request.contains("<string>main</string>") ->
                    Reply(200, result("<array><data></data></array>"))
                request.contains("<methodName>d.multicall2</methodName>") &&
                    request.contains("<string>default</string>") -> Reply(200, result(row))
                else -> error("Unexpected RPC in exact-client read fixture")
            }
        }.use { fixture ->
            val client = RTorrentClientAdapter(RTorrentRemote(RemoteCredentials(fixture.endpoint, "", "")))
            assertEquals(hash, client.torrent(hash)?.hash)
            assertEquals(listOf(hash), client.torrents().map { it.hash })
            filteredDefault = true
            assertThrows(IllegalStateException::class.java) { runBlocking { client.torrent(hash) } }
            assertThrows(IllegalStateException::class.java) { runBlocking { client.torrents() } }
        }
    }

    @Test fun exactClientAbsenceRequiresTwoUnknownHashRepliesNotAView() = runBlocking<Unit> {
        val hash = "a".repeat(40)
        Fixture { request, _ ->
            assertTrue(request.contains("<methodName>d.hash</methodName>"))
            Reply(200, fault(-501, "Could not find info-hash."))
        }.use { fixture ->
            val client = RTorrentClientAdapter(RTorrentRemote(RemoteCredentials(fixture.endpoint, "", "")))
            assertNull(client.torrent(hash))
            assertEquals(2, fixture.methods.size)
        }
        Fixture { _, _ -> Reply(200, result("<string>${"b".repeat(40)}</string>")) }.use { fixture ->
            val client = RTorrentClientAdapter(RTorrentRemote(RemoteCredentials(fixture.endpoint, "", "")))
            assertThrows(IllegalStateException::class.java) { runBlocking { client.torrent(hash) } }
            assertEquals(1, fixture.methods.size)
        }
    }

    @Test fun fileSearchChecksReportedCountBeforeFetchAndRejectsPartialOrChangedRoster() = runBlocking<Unit> {
        val hash = "a".repeat(40)
        val wrongHash = "b".repeat(40)
        val roster = """<array><data><value><array><data>
            <value><string>dir/marker.bin</string></value>
            <value><i8>64</i8></value><value><int>1</int></value>
            </data></array></value></data></array>"""
        var beforeHash = hash
        var afterHash = hash
        var beforeCount = 1L
        var afterCount = 1L
        var headerReads = 0
        Fixture { request, _ ->
            assertTrue(request.contains("<string>$hash</string>"))
            when {
                request.contains("<methodName>system.multicall</methodName>") -> {
                    assertTrue(request.contains("<string>d.hash</string>"))
                    assertTrue(request.contains("<string>d.size_files</string>"))
                    val before = headerReads++ == 0
                    val identity = if (before) beforeHash else afterHash
                    val count = if (before) beforeCount else afterCount
                    Reply(200, result("""<array><data>
                        <value><array><data><value><string>$identity</string></value></data></array></value>
                        <value><array><data><value><i8>$count</i8></value></data></array></value>
                        </data></array>"""))
                }
                request.contains("<methodName>f.multicall</methodName>") -> Reply(200, result(roster))
                else -> Reply(200, fault(404, "Unexpected request"))
            }
        }.use { fixture ->
            val client = RTorrentClientAdapter(RTorrentRemote(RemoteCredentials(fixture.endpoint, "", "")))
            assertEquals(listOf(ClientFile(0, "dir/marker.bin", 64, null, ClientFilePriority.NORMAL)),
                client.searchFiles(hash, 2))
            assertEquals(3, fixture.methods.size)

            fun reset() { fixture.methods.clear(); headerReads = 0 }
            reset()
            beforeCount = 3
            assertThrows(FileSearchLimitReached::class.java) { runBlocking { client.searchFiles(hash, 2) } }
            assertEquals(1, fixture.methods.size)
            assertTrue(fixture.methods.none { it.contains("f.multicall") })

            reset()
            beforeCount = 2
            afterCount = 2
            assertThrows(IOException::class.java) { runBlocking { client.searchFiles(hash, 2) } }
            assertEquals(2, fixture.methods.size)

            reset()
            beforeCount = 1
            beforeHash = wrongHash
            assertThrows(IOException::class.java) { runBlocking { client.searchFiles(hash, 2) } }
            assertEquals(1, fixture.methods.size)

            reset()
            beforeHash = hash
            assertThrows(IOException::class.java) { runBlocking { client.searchFiles(hash, 2) } }
            assertEquals(3, fixture.methods.size)

            reset()
            afterCount = 1
            afterHash = wrongHash
            assertThrows(IOException::class.java) { runBlocking { client.searchFiles(hash, 2) } }
            assertEquals(3, fixture.methods.size)
        }
    }

    @Test fun methodProbeDifferentiatesUnavailableEnumeration() = runBlocking {
        Fixture { request, _ ->
            when {
                request.contains("system.client_version") -> Reply(200, result("<string>0.16</string>"))
                request.contains("system.listMethods") -> Reply(200, fault(-32601, "Method not found"))
                else -> Reply(200, fault(-32601, "Unknown"))
            }
        }.use { fixture ->
            val probe = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", "")).probe()
            assertEquals("0.16", probe.version)
            assertNull(probe.advertisedMethods)
            assertNull(probe.multicallAdvertised)
        }
    }

    @Test fun introspectionBusyOrPermissionFaultIsNotMissingCapability() = runBlocking {
        for ((code, message) in listOf(-503 to "Server busy", -403 to "Permission denied")) {
            Fixture { request, _ ->
                when {
                    request.contains("system.client_version") ->
                        Reply(200, result("<string>0.16</string>"))
                    request.contains("system.listMethods") -> Reply(200, fault(code, message))
                    else -> error("No further RPC after failed introspection")
                }
            }.use { fixture ->
                val error = assertThrows(RpcFault::class.java) {
                    runBlocking {
                        RTorrentRemote(RemoteCredentials(fixture.endpoint, "", "")).probe()
                    }
                }
                assertEquals(code.toString(), error.code)
                assertEquals(2, fixture.methods.size)
            }
        }
    }

    @Test fun methodProbeReturnsReportedCapabilities() = runBlocking {
        Fixture { request, _ ->
            when {
                request.contains("system.client_version") -> Reply(200, result("<string>0.16</string>"))
                request.contains("system.listMethods") ->
                    Reply(200, result("""<array><data>
                      <value><string>system.client_version</string></value>
                      <value><string>d.multicall2</string></value>
                    </data></array>"""))
                else -> Reply(200, fault(404, "Unexpected"))
            }
        }.use { fixture ->
            val probe = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", "")).probe()
            assertEquals(true, probe.multicallAdvertised)
            assertEquals(2, probe.advertisedMethods?.size)
        }
    }

    @Test fun redirectIsRejectedRatherThanSendingCredentialsElsewhere() = runBlocking {
        Fixture { _, _ -> Reply(302, "Moved") }.use { fixture ->
            try {
                RTorrentRemote(RemoteCredentials(fixture.endpoint, "user", "password")).version()
                fail("Redirect must not be followed")
            } catch (expected: IOException) {
                assertTrue(expected.message.orEmpty().contains("302"))
            }
        }
    }

    @Test fun plainHttpToNonLoopbackIsRefusedBeforeConnection() {
        try {
            RTorrentRemote(RemoteCredentials("http://example.org/RPC2", "", ""))
            fail("Remote HTTP without TLS must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("HTTPS"))
        }
    }
    @Test fun optionalRatesFaultFallsBackToMinimumFields() = runBlocking {
        var triedExtended = false
        Fixture { request, _ ->
            if (request.contains("d.down.rate=")) {
                triedExtended = true
                Reply(200, fault(-32601, "Method d.down.rate not defined"))
            } else Reply(200, result("""<array><data><value><array><data>
                <value><string>AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA</string></value>
                <value><string>Old server sample</string></value>
                <value><i8>100</i8></value>
                <value><i8>70</i8></value>
                <value><int>1</int></value>
                <value><string>/data</string></value>
            </data></array></value></data></array>"""))
        }.use { fixture ->
            val items = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", "")).listTransfers()
            assertTrue(triedExtended)
            assertEquals(1, items.size)
            assertNull(items.single().downBytesPerSecond)
            assertEquals("Old server sample", items.single().name)
        }
    }

    @Test fun serverBusyAndPermissionFaultsDoNotTriggerSecondInventoryRequest() = runBlocking {
        for ((code, message) in listOf(-503 to "Server busy", -403 to "Permission denied")) {
            Fixture { request, _ ->
                assertTrue(request.contains("<methodName>d.multicall2</methodName>"))
                Reply(200, fault(code, message))
            }.use { fixture ->
                val observed = assertThrows(RpcFault::class.java) {
                    runBlocking {
                        RTorrentRemote(RemoteCredentials(fixture.endpoint, "", "")).listTransfers()
                    }
                }
                assertEquals(code.toString(), observed.code)
                assertEquals("Do not retry inventory after an operational RPC fault",
                    1, fixture.methods.size)
            }
        }
    }

    @Test fun readOnlyFileInspectionUsesValidHash() = runBlocking {
        Fixture { request, _ ->
            assertTrue(request.contains("f.multicall"))
            Reply(200, result("""<array><data><value><array><data>
                <value><string>Season 01/Episode 01.mkv</string></value>
                <value><i8>2048</i8></value>
                <value><int>1</int></value>
            </data></array></value></data></array>"""))
        }.use { fixture ->
            val files = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
                .listFiles("A".repeat(40))
            assertEquals(1, files.size)
            assertEquals(2048L, files.first().sizeBytes)
            assertEquals("Season 01/Episode 01.mkv", files.first().path)
        }
    }

    @Test fun rejectsArbitraryViewAndInvalidFileHashBeforeRpc() = runBlocking {
        Fixture { _, _ -> Reply(200, result("<string>unneeded</string>")) }.use { fixture ->
            val remote = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
            try {
                remote.listTransfers("main,d.stop=")
                fail("Invalid view must not reach server")
            } catch (_: IllegalArgumentException) { }
            try {
                remote.listFiles("../unsafe")
                fail("Invalid hash must not reach server")
            } catch (_: IllegalArgumentException) { }
            assertTrue(fixture.methods.isEmpty())
        }
    }

    @Test fun duplicateCaseVariantInfohashFailsClosedInsteadOfRenderingOrMutating() = runBlocking {
        val identity = "aB".repeat(20)
        fun row(hash: String, name: String): String =
            "<value><array><data>" +
                "<value><string>$hash</string></value>" +
                "<value><string>$name</string></value>" +
                "<value><i8>100</i8></value><value><i8>30</i8></value>" +
                "<value><int>1</int></value><value><string>/test</string></value>" +
                "<value><i8>0</i8></value><value><i8>0</i8></value>" +
                "<value><i8>0</i8></value></data></array></value>"
        Fixture { request, _ ->
            assertTrue(request.contains("<methodName>d.multicall2</methodName>"))
            Reply(200, result("<array><data>" +
                row(identity, "First title") +
                row(identity.uppercase(), "Conflicting title") +
                "</data></array>"))
        }.use { fixture ->
            val remote = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
            try {
                remote.listTransfers()
                fail("A duplicate torrent identity must not enter the native queue")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().contains("duplicate"))
            }
            assertEquals(1, fixture.methods.size)
            assertTrue(fixture.methods.single().contains("d.multicall2"))
            assertFalse(fixture.methods.single().contains("d.erase"))
        }
    }

    @Test fun rejectsMalformedInfohashRowsWithoutSilentlyUsingTheirValues() = runBlocking {
        fun row(hash: String): String = "<value><array><data>" +
            "<value><string>$hash</string></value>" +
            "<value><string>Untrusted server title</string></value>" +
            "<value><i8>100</i8></value><value><i8>30</i8></value>" +
            "<value><int>1</int></value><value><string>/data</string></value>" +
            "<value><i8>0</i8></value><value><i8>0</i8></value>" +
            "<value><i8>0</i8></value></data></array></value>"

        for (invalid in listOf("ABCDEF", "G".repeat(40), "a".repeat(39),
                "b".repeat(41), "a".repeat(65), "a".repeat(40) + "spoof")) {
            Fixture { request, _ ->
                assertTrue(request.contains("<methodName>d.multicall2</methodName>"))
                Reply(200, result("<array><data>" + row(invalid) + "</data></array>"))
            }.use { fixture ->
                val remote = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
                try {
                    remote.listTransfers()
                    fail("Malformed torrent ID must block publication: $invalid")
                } catch (expected: IllegalArgumentException) {
                    assertTrue(expected.message.orEmpty().contains("infohash"))
                }
                assertEquals(1, fixture.methods.size)
                assertFalse(fixture.methods.single().contains("d.erase"))
            }
        }
    }

    @Test fun acceptsProperHexV2LengthAsDistinctTransferIdentity() = runBlocking {
        val valid = "ab".repeat(32)
        Fixture { request, _ ->
            assertTrue(request.contains("<methodName>d.multicall2</methodName>"))
            Reply(200, result("""<array><data><value><array><data>
                <value><string>$valid</string></value>
                <value><string>Sixty-four hex test</string></value>
                <value><i8>100</i8></value><value><i8>30</i8></value>
                <value><int>0</int></value><value><string>/data</string></value>
                <value><i8>0</i8></value><value><i8>0</i8></value>
                <value><i8>0</i8></value>
            </data></array></value></data></array>"""))
        }.use { fixture ->
            assertEquals(valid, RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
                .listTransfers().single().hash)
            assertEquals(1, fixture.methods.size)
        }
    }


    private fun hashFor(index: Int) = "%040X".format(index)

    /** Serves an oversized d.multicall2 and a paged download_list/system.multicall gateway. */
    private fun largeQueue(
        count: Int, faultHash: String? = null, relistCount: Int? = null,
        reverseRelist: Boolean = false
    ): Fixture {
        val readCount = java.util.concurrent.atomic.AtomicInteger(0)
        return Fixture { request, _ ->
        when {
            request.contains("<methodName>d.multicall2</methodName>") -> Reply(200, result("<array><data>" +
                (0 until count).joinToString("") { i ->
                    "<value><array><data><value><string>${hashFor(i)}</string></value>" +
                        "<value><string>${"Long fixture torrent name ".repeat(12)}$i</string></value>" +
                        "<value><i8>1</i8></value><value><i8>1</i8></value><value><i8>0</i8></value>" +
                        "<value><string>/data/fixture/$i</string></value><value><i8>0</i8></value>" +
                        "<value><i8>0</i8></value><value><i8>0</i8></value></data></array></value>"
                } + "</data></array>"))
            request.contains("<methodName>download_list</methodName>") -> {
                val readNumber = readCount.incrementAndGet()
                val last = if (readNumber > 1) relistCount ?: count else count
                val indexes = (0 until last).toList().let {
                    if (readNumber > 1 && reverseRelist) it.asReversed() else it
                }
                Reply(200, result("<array><data>" +
                    indexes.joinToString("") { "<value><string>${hashFor(it)}</string></value>" } +
                    "</data></array>"))
            }
            request.contains("<methodName>system.multicall</methodName>") -> {
                val calls = Regex("<name>methodName</name><value><string>([a-z_.]+)</string></value></member>" +
                    "<member><name>params</name><value><array><data><value><string>([0-9A-F]{40})</string>")
                    .findAll(request).map { it.groupValues[1] to it.groupValues[2] }.toList()
                Reply(200, result("<array><data>" + calls.joinToString("") { (method, hash) ->
                    if (hash == faultHash) """<value><struct><member><name>faultCode</name><value><int>-501</int></value></member>
                        <member><name>faultString</name><value><string>Could not find info-hash.</string></value></member></struct></value>"""
                    else {
                        val index = hash.toInt(16)
                        val value = when (method) {
                            "d.hash" -> "<string>$hash</string>"
                            "d.name" -> "<string>Torrent $index</string>"
                            "d.directory" -> "<string>/data/fixture/$index</string>"
                            "d.size_bytes" -> "<i8>${1000 + index}</i8>"
                            "d.completed_bytes" -> "<i8>$index</i8>"
                            "d.state" -> "<i8>${index % 2}</i8>"
                            else -> "<i8>7</i8>"
                        }
                        "<value><array><data><value>$value</value></data></array></value>"
                    }
                } + "</data></array>"))
            }
            else -> Reply(200, fault(404, "Unexpected RPC method"))
        }
        }
    }

    @Test fun queueTooLargeForOneReplyIsReadInBoundedPages() = runBlocking {
        largeQueue(7_000).use { fixture ->
            val remote = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
            val listed = remote.listTransfers()
            assertEquals(7_000, listed.size)
            assertEquals(hashFor(0), listed.first().hash)
            assertEquals(hashFor(6_999), listed.last().hash)
            assertEquals("Torrent 4321", listed[4321].name)
            assertEquals("/data/fixture/4321", listed[4321].directory)
            assertEquals(1000L + 4321, listed[4321].sizeBytes)
            assertEquals(7L, listed[4321].downBytesPerSecond)
            assertTrue(listed[4321].started)
            val methods = fixture.methods.map { Regex("<methodName>([a-z_.0-9]+)</methodName>").find(it)!!.groupValues[1] }
            assertEquals(listOf("d.multicall2", "download_list"), methods.take(2))
            // One rich-field probe plus ceil(7000 / 250) pages; every request is read-only.
            assertEquals(1 + 28, methods.count { it == "system.multicall" })
            assertEquals(setOf("d.multicall2", "download_list", "system.multicall"), methods.toSet())
            val getters = fixture.methods.flatMap { body ->
                Regex("<name>methodName</name><value><string>([a-z_.]+)</string>").findAll(body).map { it.groupValues[1] }.toList()
            }.toSet()
            assertEquals(setOf("d.hash", "d.name", "d.size_bytes", "d.completed_bytes", "d.state",
                "d.directory", "d.down.rate", "d.up.rate", "d.ratio"), getters)
            assertTrue(fixture.methods.all { it.length < 4_194_304 })
        }
    }

    @Test fun initiallyEmptyPagedViewMustRejectNewlyVisibleTorrent() = runBlocking {
        largeQueue(0, relistCount = 1).use { fixture ->
            val remote = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
            val received = assertThrows(IllegalStateException::class.java) {
                runBlocking { remote.listTransfersPaged("main") }
            }
            assertTrue(received.message.orEmpty().contains("membership changed"))
            assertEquals(2, fixture.methods.count {
                it.contains("<methodName>download_list</methodName>")
            })
            assertFalse(fixture.methods.any {
                it.contains("<methodName>system.multicall</methodName>")
            })
        }
    }

    @Test fun stableEmptyPagedViewCanReturnEmptyWithoutPageRequests() = runBlocking {
        largeQueue(0).use { fixture ->
            val remote = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
            assertTrue(remote.listTransfersPaged("main").isEmpty())
            assertEquals(2, fixture.methods.count {
                it.contains("<methodName>download_list</methodName>")
            })
            assertEquals(2, fixture.methods.size)
        }
    }

    @Test fun changedMembershipDuringPagedReadFailsClosed() = runBlocking {
        largeQueue(2, relistCount = 1).use { fixture ->
            val remote = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
            val thrown = assertThrows(IllegalStateException::class.java) {
                runBlocking { remote.listTransfersPaged("main") }
            }
            assertTrue(thrown.message.orEmpty().contains("membership changed"))
            assertEquals(2, fixture.methods.count {
                it.contains("<methodName>download_list</methodName>")
            })
            assertFalse(fixture.methods.any { it.contains("<methodName>d.erase</methodName>") })
        }
    }

    @Test fun reorderedMembershipDuringPagedReadIsStillComplete() = runBlocking {
        largeQueue(2, reverseRelist = true).use { fixture ->
            val remote = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
            val transfers = remote.listTransfersPaged("main")
            assertEquals(listOf(hashFor(0), hashFor(1)), transfers.map { it.hash })
            assertEquals(2, fixture.methods.count {
                it.contains("<methodName>download_list</methodName>")
            })
        }
    }

    @Test fun torrentVanishingDuringPagedReadFailsTheWholeSnapshotClosed() {
        largeQueue(7_000, faultHash = hashFor(5_000)).use { fixture ->
            val remote = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
            try {
                runBlocking { remote.listTransfers() }
                fail("A partial list must not be published")
            } catch (expected: RpcFault) {
                assertTrue(expected.message.orEmpty().contains("refresh"))
            }
        }
    }

    @Test fun codecReportsWideRepliesDistinctlyFromHostileNesting() {
        val wide = result("<array><data>" + "<value><i8>1</i8></value>".repeat(13_000) + "</data></array>")
        assertThrows(XmlRpcSizeLimitExceeded::class.java) { XmlRpcCodec.response(wide) }
        val deep = result("<array><data>".repeat(30) + "<value><i8>1</i8></value>" + "</data></array>".repeat(30))
        val failure = assertThrows(IllegalArgumentException::class.java) { XmlRpcCodec.response(deep) }
        assertFalse(failure is XmlRpcSizeLimitExceeded)
    }

    @Test fun defaultPlaceBackendFaultDoesNotLookLikeMissingServerDefault() = runBlocking {
        for ((code, reason) in listOf(-503 to "Server busy", -403 to "Permission denied")) {
            Fixture { request, _ ->
                assertTrue(request.contains("<methodName>directory.default</methodName>"))
                Reply(200, fault(code, reason))
            }.use { fixture ->
                val observed = assertThrows(RpcFault::class.java) {
                    runBlocking {
                        RTorrentRemote(RemoteCredentials(fixture.endpoint, "", "")).defaultDirectory()
                    }
                }
                assertEquals(code.toString(), observed.code)
                assertEquals(1, fixture.methods.size)
            }
        }
    }

    @Test fun defaultDirectoryIsReadOnlyAndValidated() = runBlocking {
        for ((reply, expected) in listOf(
            result("<string>/home/dev/downloads/</string>") to "/home/dev/downloads",
            result("<string>relative/path</string>") to null,
            fault(-506, "Method 'directory.default' not defined") to null)) {
            Fixture { request, _ ->
                assertTrue(request.contains("<methodName>directory.default</methodName>"))
                Reply(200, reply)
            }.use { fixture ->
                assertEquals(expected, RTorrentRemote(RemoteCredentials(fixture.endpoint, "", "")).defaultDirectory())
            }
        }
    }

    @Test fun lookupNameIsExactAndTreatsUnknownHashAsAbsent() = runBlocking {
        val known = "A".repeat(40)
        Fixture { request, _ ->
            assertTrue(request.contains("<methodName>d.name</methodName>"))
            if (request.contains(known)) Reply(200, result("<string>Fixture name</string>"))
            else Reply(200, fault(-501, "Could not find info-hash."))
        }.use { fixture ->
            val remote = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
            assertEquals("Fixture name", remote.lookupName(known))
            assertNull(remote.lookupName("B".repeat(40)))
            try { remote.lookupName("not-a-hash"); fail("must refuse") } catch (_: IllegalArgumentException) { }
        }
    }

    private fun eraseFixtureRow(hash: String, name: String, directory: String): String =
        "<value><array><data>" +
            "<value><string>$hash</string></value>" +
            "<value><string>$name</string></value>" +
            "<value><i8>100</i8></value><value><i8>40</i8></value>" +
            "<value><int>0</int></value>" +
            "<value><string>$directory</string></value>" +
            "<value><i8>0</i8></value><value><i8>0</i8></value>" +
            "<value><i8>0</i8></value></data></array></value>"

    @Test fun eraseNeverTreatsHiddenTransferAsAlreadyAbsent() = runBlocking {
        val hash = "A".repeat(40)
        Fixture { request, _ ->
            when {
                request.contains("<methodName>d.multicall2</methodName>") ->
                    Reply(200, result("<array><data></data></array>"))
                request.contains("<methodName>d.hash</methodName>") ->
                    Reply(200, result("<string>$hash</string>"))
                else -> Reply(200, fault(-32601, "Unexpected mutation"))
            }
        }.use { fixture ->
            assertThrows(IllegalStateException::class.java) {
                runBlocking { RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
                    .eraseFromSession(hash, "Example", "/data") }
            }
            assertEquals(2, fixture.methods.size)
            assertFalse(fixture.methods.any { it.contains("<methodName>d.erase</methodName>") })
        }
    }

    @Test fun eraseReportsAlreadyAbsentOnlyForExactHashNotFound() = runBlocking {
        val hash = "B".repeat(40)
        Fixture { request, _ ->
            when {
                request.contains("<methodName>d.multicall2</methodName>") ->
                    Reply(200, result("<array><data></data></array>"))
                request.contains("<methodName>d.hash</methodName>") ->
                    Reply(200, fault(-501, "Could not find info-hash."))
                else -> Reply(200, fault(-32601, "Unexpected mutation"))
            }
        }.use { fixture ->
            val result = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
                .eraseFromSession(hash, "Example", "/data")
            assertTrue(result is SessionEraseOutcome.AlreadyAbsent)
            assertEquals("Main-view read plus two independent exact-hash misses", 3,
                fixture.methods.size)
            assertEquals(2, fixture.methods.count {
                it.contains("<methodName>d.hash</methodName>") })
            assertFalse(fixture.methods.any { it.contains("<methodName>d.erase</methodName>") })
        }
    }

    @Test fun eraseRefusesIfMoveConsentExpiresDuringWriteAuthentication() = runBlocking {
        val hash = "C".repeat(40)
        val authorized = AtomicBoolean(true)
        Fixture { request, _ ->
            when {
                request.contains("<methodName>d.multicall2</methodName>") ->
                    Reply(200, result("<array><data>" +
                        eraseFixtureRow(hash, "Example", "/data") + "</data></array>"))
                request.contains("<methodName>d.name</methodName>") ->
                    Reply(200, result("<string>Example</string>"))
                request.contains("<methodName>d.directory</methodName>") ->
                    Reply(200, result("<string>/data</string>"))
                request.contains("<methodName>d.hash</methodName>") ->
                    Reply(200, result("<string>$hash</string>"))
                request.contains("<methodName>d.custom5</methodName>") ->
                    Reply(200, result("<string></string>"))
                request.contains("<methodName>system.client_version</methodName>") -> {
                    authorized.set(false)
                    Reply(401, "Write authentication challenge")
                }
                else -> Reply(200, fault(-32601, "Unexpected RPC method"))
            }
        }.use { fixture ->
            val remote = RTorrentRemote(RemoteCredentials(fixture.endpoint, "demo", "fixture-secret"))
            val refusal = assertThrows(ClientRefusedException::class.java) {
                runBlocking {
                    remote.eraseFromSession(hash, "Example", "/data") {
                        if (!authorized.get()) throw ClientRefusedException("Connection changed")
                    }
                }
            }
            assertEquals("Connection changed", refusal.message)
            assertEquals(1, fixture.methods.count { it.contains("<methodName>system.client_version</methodName>") })
            assertFalse(fixture.methods.any { it.contains("<methodName>d.erase</methodName>") })
        }
    }

    @Test fun eraseAcknowledgementDoesNotVerifyRemovalWhenOnlyViewDropsHash() = runBlocking {
        val hash = "C".repeat(40)
        var erased = false
        Fixture { request, _ ->
            when {
                request.contains("<methodName>d.multicall2</methodName>") ->
                    Reply(200, result("<array><data>" +
                        eraseFixtureRow(hash, "Example", "/data") + "</data></array>"))
                request.contains("<methodName>d.name</methodName>") ->
                    Reply(200, result("<string>Example</string>"))
                request.contains("<methodName>d.directory</methodName>") ->
                    Reply(200, result("<string>/data</string>"))
                request.contains("<methodName>d.hash</methodName>") ->
                    Reply(200, result("<string>$hash</string>"))
                request.contains("<methodName>d.custom5</methodName>") -> Reply(200, result("<string></string>"))
                request.contains("<methodName>d.erase</methodName>") -> {
                    erased = true
                    Reply(200, result("<int>0</int>"))
                }
                else -> Reply(200, fault(-32601, "Unexpected method"))
            }
        }.use { fixture ->
            val result = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
                .eraseFromSession(hash, "Example", "/data")
            assertTrue(erased)
            assertTrue(result is SessionEraseOutcome.PendingRemoval)
            assertEquals(1, fixture.methods.count { it.contains("<methodName>d.erase</methodName>") })
            assertEquals(3, fixture.methods.count { it.contains("<methodName>d.hash</methodName>") })
        }
    }

    @Test fun eraseVerifiesRemovalWithExactHashAbsenceAfterAcknowledgement() = runBlocking {
        val hash = "D".repeat(40)
        var erased = false
        Fixture { request, _ ->
            when {
                request.contains("<methodName>d.multicall2</methodName>") ->
                    Reply(200, result("<array><data>" +
                        eraseFixtureRow(hash, "Example", "/data") + "</data></array>"))
                request.contains("<methodName>d.name</methodName>") ->
                    Reply(200, result("<string>Example</string>"))
                request.contains("<methodName>d.directory</methodName>") ->
                    Reply(200, result("<string>/data</string>"))
                request.contains("<methodName>d.hash</methodName>") ->
                    if (erased) Reply(200, fault(-501, "Could not find info-hash."))
                    else Reply(200, result("<string>$hash</string>"))
                request.contains("<methodName>d.custom5</methodName>") -> Reply(200, result("<string></string>"))
                request.contains("<methodName>d.erase</methodName>") -> {
                    erased = true
                    Reply(200, result("<int>0</int>"))
                }
                else -> Reply(200, fault(-32601, "Unexpected method"))
            }
        }.use { fixture ->
            val result = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
                .eraseFromSession(hash, "Example", "/data")
            assertTrue(erased)
            assertTrue(result is SessionEraseOutcome.VerifiedRemoved)
            assertEquals(1, fixture.methods.count { it.contains("<methodName>d.erase</methodName>") })
        }
    }

    @Test fun erasePostWriteServerFaultCannotVerifyRemoval() = runBlocking {
        val hash = "E".repeat(40)
        var erased = false
        Fixture { request, _ ->
            when {
                request.contains("<methodName>d.multicall2</methodName>") ->
                    Reply(200, result("<array><data>" +
                        eraseFixtureRow(hash, "Example", "/data") + "</data></array>"))
                request.contains("<methodName>d.name</methodName>") ->
                    Reply(200, result("<string>Example</string>"))
                request.contains("<methodName>d.directory</methodName>") ->
                    Reply(200, result("<string>/data</string>"))
                request.contains("<methodName>d.hash</methodName>") ->
                    if (erased) Reply(200, fault(-503, "Server busy"))
                    else Reply(200, result("<string>$hash</string>"))
                request.contains("<methodName>d.custom5</methodName>") -> Reply(200, result("<string></string>"))
                request.contains("<methodName>d.erase</methodName>") -> {
                    erased = true
                    Reply(200, result("<int>0</int>"))
                }
                else -> Reply(200, fault(-32601, "Unexpected method"))
            }
        }.use { fixture ->
            val result = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
                .eraseFromSession(hash, "Example", "/data")
            assertTrue(result is SessionEraseOutcome.Uncertain)
            assertEquals(1, fixture.methods.count { it.contains("<methodName>d.erase</methodName>") })
        }
    }

    @Test fun mismatchedExactHashReplyBlocksEraseBeforeMutation() = runBlocking {
        val hash = "F".repeat(40)
        Fixture { request, _ ->
            when {
                request.contains("<methodName>d.multicall2</methodName>") ->
                    Reply(200, result("<array><data>" +
                        eraseFixtureRow(hash, "Example", "/data") + "</data></array>"))
                request.contains("<methodName>d.hash</methodName>") ->
                    Reply(200, result("<string>AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA</string>"))
                else -> Reply(200, fault(-32601, "Unexpected mutation"))
            }
        }.use { fixture ->
            assertThrows(IllegalStateException::class.java) {
                runBlocking { RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
                    .eraseFromSession(hash, "Example", "/data") }
            }
            assertFalse(fixture.methods.any { it.contains("<methodName>d.erase</methodName>") })
        }
    }


    @Test fun exactHashLookupDoesNotMistakeServerFaultForMissingTorrent() = runBlocking {
        val hash = "A".repeat(40)
        for (faultCode in listOf(-32601, -503)) {
            Fixture { request, _ ->
                assertTrue(request.contains("<methodName>d.name</methodName>"))
                Reply(200, fault(faultCode, "Server rejected exact-hash lookup"))
            }.use { fixture ->
                val remote = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
                val received = assertThrows(RpcFault::class.java) {
                    runBlocking { remote.lookupName(hash) }
                }
                assertEquals(faultCode.toString(), received.code)
                assertEquals(1, fixture.methods.size)
                assertFalse(fixture.methods.single().contains("load."))
            }
        }
    }


    @Test fun unknownInfoHashIsRecognisedForLegacyAndModernRTorrentOnly() {
        assertTrue(RpcFault("-501", "Could not find info-hash.").isUnknownInfoHash())
        assertTrue(RpcFault("-500", "invalid parameters: info-hash not found").isUnknownInfoHash())
        // Same codes with other meanings, and unknown methods, never prove absence.
        assertFalse(RpcFault("-500", "Bad return code.").isUnknownInfoHash())
        assertFalse(RpcFault("-501", "expected a text value").isUnknownInfoHash())
        assertFalse(RpcFault("-506", "method 'd.name' not defined").isUnknownInfoHash())
        assertFalse(RpcFault("-32601", "info-hash not found").isUnknownInfoHash())
    }

    @Test fun modernRTorrentUnknownHashReplyReadsAsAbsentForExactLookup() = runBlocking {
        Fixture { request, _ ->
            assertTrue(request.contains("<methodName>d.name</methodName>"))
            Reply(200, fault(-500, "invalid parameters: info-hash not found"))
        }.use { fixture ->
            val remote = RTorrentRemote(RemoteCredentials(fixture.endpoint, "", ""))
            assertNull(remote.lookupName("B".repeat(40)))
        }
    }
}
