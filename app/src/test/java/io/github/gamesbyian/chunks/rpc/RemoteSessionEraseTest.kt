package io.github.gamesbyian.chunks.rpc

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RemoteSessionEraseTest {
    private val hash = "ab".repeat(20)
    private val directory = "/home/dev/Public Examples"
    private val name = "public-example.ogg"

    private fun value(s: String) = "<value><string>" + s + "</string></value>"
    private fun number(n: Int) = "<value><i8>" + n + "</i8></value>"
    private fun rows(present: Boolean, nameOverride: String): String {
        if (!present) return "<value><array><data></data></array></value>"
        val columns = listOf(value(hash), value(nameOverride), number(5),
            number(0), number(0), value(directory), number(0), number(0), number(0))
        return "<value><array><data><value><array><data>" +
            columns.joinToString("") + "</data></array></value></data></array></value>"
    }

    private fun unknownHashFault() = """<methodResponse><fault><value><struct>
        <member><name>faultCode</name><value><int>-501</int></value></member>
        <member><name>faultString</name><value><string>Could not find info-hash.</string></value></member>
        </struct></value></fault></methodResponse>"""

    private fun fault(code: Int, text: String) = "<methodResponse><fault><value><struct><member><name>faultCode</name><value><int>" +
        code + "</int></value></member><member><name>faultString</name><value><string>" + text +
        "</string></value></member></struct></value></fault></methodResponse>"
    private fun reply(body: String) = "<methodResponse><params><param>$body</param></params></methodResponse>"

    private suspend fun withServer(
        initialName: String = name,
        applyErase: Boolean = true,
        prewriteName: String? = null,
        prewriteDirectory: String? = null,
        marker: String? = null,
        listed: List<String>? = null,
        hooks: String? = null,
        markerStatus: Int = 200,
        action: suspend (RTorrentRemote, MutableList<String>) -> Unit
    ) {
        var present = true
        var currentName = initialName
        var currentDirectory = directory
        val methods = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/RPC2") { exchange ->
            val payload = exchange.requestBody.bufferedReader().use { it.readText() }
            val method = Regex("<methodName>([^<]+)</methodName>")
                .find(payload)?.groupValues?.get(1).orEmpty()
            methods.add(method)
            if (method == "d.erase" && applyErase) present = false
            // Simulate another client editing the session after the first
            // main-view snapshot, but before the pre-erase exact-hash checks.
            if (method == "d.hash" && present) {
                if (prewriteName != null) currentName = prewriteName
                if (prewriteDirectory != null) currentDirectory = prewriteDirectory
            }
            val xmlBody = when (method) {
                "d.multicall2" -> rows(present, initialName)
                "d.hash" -> value(hash)
                "d.name" -> value(currentName)
                "d.directory" -> value(currentDirectory)
                "d.erase" -> number(0)
                else -> number(0)
            }
            val reply = if (method == "d.hash" && !present) unknownHashFault()
                else if (method == "d.custom5" && marker != null) marker
                else if (method == "method.get") hooks ?: fault(-506, "Method 'method.get' not defined")
                else if (method == "system.listMethods") listed?.let { names -> reply("<value><array><data>" +
                    names.joinToString("") { value(it) } + "</data></array></value>") } ?: fault(-506, "Method 'system.listMethods' not defined")
                else "<methodResponse><params><param>" + xmlBody +
                    "</param></params></methodResponse>"
            val xml = reply.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(if (method == "d.custom5") markerStatus else 200, xml.size.toLong())
            exchange.responseBody.use { it.write(xml) }
        }
        server.start()
        try {
            val remote = RTorrentRemote(RemoteCredentials(
                "http://127.0.0.1:" + server.address.port + "/RPC2", "", ""))
            action(remote, methods)
        } finally { server.stop(0) }
    }

    @Test fun erasesOneExactHashAndVerifiesAbsence() = runBlocking {
        withServer { remote, methods ->
            assertEquals(SessionEraseOutcome.VerifiedRemoved(hash),
                remote.eraseFromSession(hash, name, directory))
            assertEquals(listOf("d.multicall2", "d.hash", "d.name", "d.directory", "d.hash", "d.custom5", "d.erase", "d.hash", "d.hash"), methods)
            assertEquals(SessionEraseOutcome.AlreadyAbsent(hash),
                remote.eraseFromSession(hash, name, directory))
            assertEquals(1, methods.count { it == "d.erase" })
        }
    }

    private fun hookMap(vararg hooks: Pair<String, String>) = reply("<value><struct>" + hooks.joinToString("") {
        "<member><name>${it.first}</name>" + value(it.second) + "</member>" } + "</struct></value>")
    private val builtIn = arrayOf("!_download_list" to "ui.unfocus_download=", "~_delete_tied" to "d.delete_tied=")

    @Test fun aLabelInTheMarkerFieldBlocksRemovalOnlyWhileAHookCouldActOnIt() = runBlocking {
        for (label in listOf("tv", "1")) {
            for (ignored in listOf(hookMap(*builtIn), hookMap())) withServer(marker = reply(value(label)), hooks = ignored) { remote, methods ->
                assertEquals(SessionEraseOutcome.VerifiedRemoved(hash), remote.eraseFromSession(hash, name, directory))
                assertEquals(1, methods.count { it == "d.erase" })
            }
            for (possible in listOf(hookMap(*builtIn, "erasedata0me" to "branch=d.custom5=,d.open="),
                hookMap(*builtIn, "mine" to "execute={/home/me/after-erase.sh}"), hookMap("mine" to "my.own.method="),
                reply(value("unexpected")), null)) withServer(marker = reply(value(label)), hooks = possible) { remote, methods ->
                assertTrue(runCatching { remote.eraseFromSession(hash, name, directory) }.exceptionOrNull() is ClientRefusedException)
                assertFalse(methods.contains("d.erase"))
            }
        }
    }

    @Test fun anHttpFailureWhileReadingTheMarkerIsARefusalNotAnUncertainRemoval() = runBlocking {
        for (status in listOf(403, 404, 503)) withServer(marker = reply(value("")), markerStatus = status) { remote, methods ->
            assertTrue(runCatching { remote.eraseFromSession(hash, name, directory) }.exceptionOrNull() is ClientRefusedException)
            assertFalse(methods.contains("d.erase"))
        }
    }

    @Test fun staleTorrentNameBlocksMutation() = runBlocking {
        withServer(initialName = "renamed-by-another-user") { remote, methods ->
            try {
                remote.eraseFromSession(hash, name, directory)
                fail("Stale torrent state must be refused")
            } catch (_: IllegalArgumentException) { }
            assertEquals(listOf("d.multicall2"), methods)
        }
    }

    @Test fun renameAfterViewSnapshotRefusesSessionErase() = runBlocking {
        withServer(prewriteName = "renamed-by-another-client") { remote, methods ->
            try {
                remote.eraseFromSession(hash, name, directory)
                fail("A stale name must not authorize session removal")
            } catch (_: IllegalStateException) { }
            assertEquals(listOf("d.multicall2", "d.hash", "d.name", "d.directory"), methods)
            assertFalse(methods.contains("d.erase"))
        }
    }

    @Test fun relocationAfterViewSnapshotRefusesSessionErase() = runBlocking {
        withServer(prewriteDirectory = "/home/dev/moved-by-another-client") { remote, methods ->
            try {
                remote.eraseFromSession(hash, name, directory)
                fail("A stale directory must not authorize session removal")
            } catch (_: IllegalStateException) { }
            assertEquals(listOf("d.multicall2", "d.hash", "d.name", "d.directory"), methods)
            assertFalse(methods.contains("d.erase"))
        }
    }

    @Test fun acknowledgedEraseWithoutGoneReadbackIsPendingNotVerified() = runBlocking {
        withServer(applyErase = false) { remote, methods ->
            assertEquals(SessionEraseOutcome.PendingRemoval(hash),
                remote.eraseFromSession(hash, name, directory))
            assertEquals(listOf("d.multicall2", "d.hash", "d.name", "d.directory", "d.hash", "d.custom5", "d.erase", "d.hash"), methods)
        }
    }

    @Test fun gatewayFailureAfterRealEraseIsUncertainWithNoBlindRetry() = runBlocking {
        var present = true
        var eraseCalls = 0
        val methods = mutableListOf<String>()
        val server = HttpServer.create(
            InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/RPC2") { exchange ->
            val body = exchange.requestBody.bufferedReader().use { it.readText() }
            val method = Regex("<methodName>([^<]+)</methodName>")
                .find(body)?.groupValues?.get(1).orEmpty()
            methods.add(method)
            if (method == "d.erase") {
                // The engine applied the requested write, but the proxy lost
                // the acknowledgement. Another erase MUST NOT be auto-issued.
                eraseCalls++
                present = false
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
            } else {
                val reply = if (method == "d.hash" && !present) unknownHashFault()
                    else "<methodResponse><params><param>" +
                        (when (method) {
                            "d.hash" -> value(hash)
                            "d.name" -> value(name)
                            "d.directory" -> value(directory)
                            "d.custom5" -> value("")
                            else -> rows(present, name)
                        }) +
                        "</param></params></methodResponse>"
                val encoded = reply.toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(200, encoded.size.toLong())
                exchange.responseBody.use { it.write(encoded) }
            }
        }
        server.start()
        try {
            val client = RTorrentRemote(RemoteCredentials(
                "http://127.0.0.1:${server.address.port}/RPC2", "", ""))
            assertEquals(SessionEraseOutcome.Uncertain(hash),
                client.eraseFromSession(hash, name, directory))
            assertEquals(1, eraseCalls)
            assertEquals(listOf("d.multicall2", "d.hash", "d.name", "d.directory", "d.hash", "d.custom5", "d.erase"), methods)
            // Only a separately initiated read-only reconciliation is safe.
            assertEquals(SessionEraseOutcome.AlreadyAbsent(hash),
                client.eraseFromSession(hash, name, directory))
            assertEquals(1, eraseCalls)
            assertEquals(listOf("d.multicall2", "d.hash", "d.name", "d.directory", "d.hash", "d.custom5", "d.erase", "d.multicall2", "d.hash", "d.hash"), methods)
        } finally { server.stop(0) }
    }


    @Test fun briefAbsentAfterAcknowledgedEraseDoesNotVerifyRemoval() = runBlocking {
        val methods = mutableListOf<String>()
        var eraseCalls = 0
        var postEraseHashReads = 0
        val server = HttpServer.create(
            InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/RPC2") { exchange ->
            val request = exchange.requestBody.bufferedReader().use { it.readText() }
            val method = Regex("<methodName>([^<]+)</methodName>")
                .find(request)?.groupValues?.get(1).orEmpty()
            methods += method
            if (method == "d.erase") eraseCalls++
            if (method == "d.hash" && eraseCalls > 0) postEraseHashReads++
            val missing = method == "d.hash" && eraseCalls > 0 && postEraseHashReads == 1
            val xml = if (missing) unknownHashFault()
                else "<methodResponse><params><param>" +
                    (when (method) {
                        "d.multicall2" -> rows(true, name)
                        "d.hash" -> value(hash)
                        "d.name" -> value(name)
                        "d.directory" -> value(directory)
                        "d.custom5" -> value("")
                        "d.erase" -> number(0)
                        else -> error("Unexpected request")
                    }) + "</param></params></methodResponse>"
            val bytes = xml.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val remote = RTorrentRemote(RemoteCredentials(
                "http://127.0.0.1:" + server.address.port + "/RPC2", "", ""))
            assertEquals(SessionEraseOutcome.PendingRemoval(hash),
                remote.eraseFromSession(hash, name, directory))
            assertEquals(1, eraseCalls)
            assertEquals(listOf("d.multicall2", "d.hash", "d.name", "d.directory",
                "d.hash", "d.custom5", "d.erase", "d.hash", "d.hash"), methods)
        } finally { server.stop(0) }
    }

    @Test fun transientMissingHiddenJobCannotClaimAlreadyAbsent() = runBlocking {
        val methods = mutableListOf<String>()
        var hashReads = 0
        val server = HttpServer.create(
            InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/RPC2") { exchange ->
            val request = exchange.requestBody.bufferedReader().use { it.readText() }
            val method = Regex("<methodName>([^<]+)</methodName>")
                .find(request)?.groupValues?.get(1).orEmpty()
            methods += method
            if (method == "d.hash") hashReads++
            val xml = if (method == "d.hash" && hashReads == 1) unknownHashFault()
                else "<methodResponse><params><param>" +
                    (when (method) {
                        "d.multicall2" -> rows(false, name)
                        "d.hash" -> value(hash)
                        else -> error("Unexpected request")
                    }) + "</param></params></methodResponse>"
            val bytes = xml.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val remote = RTorrentRemote(RemoteCredentials(
                "http://127.0.0.1:" + server.address.port + "/RPC2", "", ""))
            try {
                remote.eraseFromSession(hash, name, directory)
                fail("Single disappearing exact hash must not prove session absence")
            } catch (_: IllegalStateException) { }
            assertEquals(listOf("d.multicall2", "d.hash", "d.hash"), methods)
            assertFalse(methods.contains("d.erase"))
        } finally { server.stop(0) }
    }

    @Test fun readOnlyRecheckOfStillPresentExactJobAllowsANewReviewButNeverErases() = runBlocking {
        withServer(applyErase = false) { remote, methods ->
            assertEquals(SessionEraseRecheck.PresentMatching,
                remote.recheckSessionErase(hash, name, directory))
            assertEquals(listOf("d.hash", "d.name", "d.directory", "d.hash"), methods)
            assertFalse(methods.contains("d.erase"))
        }
    }

    @Test fun readOnlyRecheckRefusesChangedNameOrDirectory() = runBlocking {
        withServer(prewriteName = "replaced-name") { remote, methods ->
            assertEquals(SessionEraseRecheck.Changed,
                remote.recheckSessionErase(hash, name, directory))
            assertFalse(methods.contains("d.erase"))
        }
        withServer(prewriteDirectory = "/elsewhere") { remote, methods ->
            assertEquals(SessionEraseRecheck.Changed,
                remote.recheckSessionErase(hash, name, directory))
            assertFalse(methods.contains("d.erase"))
        }
    }

    @Test fun readOnlyRecheckAfterSuccessfulRemovalProvesAbsenceWithoutAnotherWrite() = runBlocking {
        withServer { remote, methods ->
            assertEquals(SessionEraseOutcome.VerifiedRemoved(hash),
                remote.eraseFromSession(hash, name, directory))
            val writes = methods.count { it == "d.erase" }
            assertEquals(SessionEraseRecheck.Absent,
                remote.recheckSessionErase(hash, name, directory))
            assertEquals(writes, methods.count { it == "d.erase" })
        }
    }


    @Test fun firstMissingHashNeedsSecondIndependentMissBeforeSessionAbsent() = runBlocking {
        for (reappears in listOf(true, false)) {
            var count = 0
            val methods = mutableListOf<String>()
            val server = HttpServer.create(
                InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
            server.createContext("/RPC2") { exchange ->
                val raw = exchange.requestBody.bufferedReader().use { it.readText() }
                val method = Regex("<methodName>([^<]+)</methodName>")
                    .find(raw)?.groupValues?.get(1).orEmpty()
                methods += method
                if (method == "d.hash") count++
                val missing = method == "d.hash" && (count == 1 || !reappears)
                val response = if (missing) unknownHashFault()
                    else "<methodResponse><params><param>" + value(hash) +
                        "</param></params></methodResponse>"
                val bytes = response.toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
            try {
                val client = RTorrentRemote(RemoteCredentials(
                    "http://127.0.0.1:" + server.address.port + "/RPC2", "", ""))
                assertEquals(
                    if (reappears) SessionEraseRecheck.Unavailable else SessionEraseRecheck.Absent,
                    client.recheckSessionErase(hash, name, directory))
                assertEquals(listOf("d.hash", "d.hash"), methods)
                assertFalse(methods.contains("d.erase"))
            } finally { server.stop(0) }
        }
    }

    @Test fun disappearanceAfterDirectoryReadAlsoRequiresIndependentConfirmation() = runBlocking {
        for (reappears in listOf(true, false)) {
            var hashReads = 0
            val methods = mutableListOf<String>()
            val server = HttpServer.create(
                InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
            server.createContext("/RPC2") { exchange ->
                val raw = exchange.requestBody.bufferedReader().use { it.readText() }
                val method = Regex("<methodName>([^<]+)</methodName>")
                    .find(raw)?.groupValues?.get(1).orEmpty()
                methods += method
                if (method == "d.hash") hashReads++
                val missing = method == "d.hash" &&
                    (hashReads == 2 || (hashReads >= 3 && !reappears))
                val response = if (missing) unknownHashFault()
                    else "<methodResponse><params><param>" +
                        (when (method) {
                            "d.hash" -> value(hash)
                            "d.name" -> value(name)
                            "d.directory" -> value(directory)
                            else -> error("Unexpected RPC method")
                        }) + "</param></params></methodResponse>"
                val bytes = response.toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
            try {
                val client = RTorrentRemote(RemoteCredentials(
                    "http://127.0.0.1:" + server.address.port + "/RPC2", "", ""))
                assertEquals(
                    if (reappears) SessionEraseRecheck.Unavailable else SessionEraseRecheck.Absent,
                    client.recheckSessionErase(hash, name, directory))
                assertEquals(listOf("d.hash", "d.name", "d.directory", "d.hash", "d.hash"), methods)
                assertFalse(methods.contains("d.erase"))
            } finally { server.stop(0) }
        }
    }

    @Test fun refusesInvalidHashesBeforeAnyNetwork() = runBlocking {
        val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:1/RPC2", "", ""))
        for (bad in listOf("../", "1234", "z".repeat(40), "ab".repeat(21))) {
            try {
                remote.eraseFromSession(bad, name, directory)
                fail("Invalid torrent hash should be refused")
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun vanishedNameThenReappearedExactHashNeverClaimsOldReviewAbsent() = runBlocking {
        for (reappears in listOf(false, true)) {
            val methods = mutableListOf<String>()
            var hashReads = 0
            val server = HttpServer.create(
                InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
            server.createContext("/RPC2") { exchange ->
                val payload = exchange.requestBody.bufferedReader().use { it.readText() }
                val method = Regex("<methodName>([^<]+)</methodName>")
                    .find(payload)?.groupValues?.get(1).orEmpty()
                methods += method
                if (method == "d.hash") hashReads++
                val missing = method == "d.name" ||
                    (method == "d.hash" && hashReads >= 2 && !reappears)
                val xml = if (missing) unknownHashFault()
                else "<methodResponse><params><param>" + value(hash) +
                    "</param></params></methodResponse>"
                val bytes = xml.toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
            try {
                val remote = RTorrentRemote(RemoteCredentials(
                    "http://127.0.0.1:${server.address.port}/RPC2", "", ""))
                assertEquals(
                    if (reappears) SessionEraseRecheck.Unavailable else SessionEraseRecheck.Absent,
                    remote.recheckSessionErase(hash, name, directory)
                )
                assertEquals(
                    if (reappears) listOf("d.hash", "d.name", "d.hash")
                    else listOf("d.hash", "d.name", "d.hash", "d.hash"), methods)
                assertFalse("Read-only recheck must not mutate rTorrent",
                    methods.contains("d.erase"))
            } finally { server.stop(0) }
        }
    }

    /** Data-integrity: a hook deletes the files of any marked job that is erased, so no discovery result is needed to refuse. */
    @Test fun aMarkedOrUninspectedJobIsNeverErasedAsKeepFiles() = runBlocking {
        val missing = fault(-506, "Method 'd.custom5' not defined")
        val cases: List<Triple<String, String, List<String>?>> = listOf(
            Triple("marked", reply(value("1")), null),
            Triple("force-marked", reply(value("2")), null),
            Triple("marked as a number", reply(number(1)), null),
            Triple("ambiguous", reply("<value><array><data></data></array></value>"), null),
            Triple("denied", fault(-507, "Command d.custom5 is not allowed for untrusted connections."), null),
            Triple("busy", fault(-503, "Server busy"), null),
            Triple("malformed", "<methodResponse>", null),
            Triple("missing without a method list", missing, null),
            Triple("missing but listed", missing, listOf("d.erase", "d.custom5")),
            Triple("missing under its old name", missing, listOf("d.erase", "d.get_custom5")),
            Triple("missing from a list that hides erase too", missing, listOf("d.name")))
        for ((label, marker, listed) in cases) withServer(marker = marker, listed = listed) { remote, methods ->
            val refused = runCatching { remote.eraseFromSession(hash, name, directory) }.exceptionOrNull()
            assertTrue("$label: $refused", refused is ClientRefusedException)
            assertEquals(label, 0, methods.count { it == "d.erase" })
        }
    }

    @Test fun aClientThatDemonstrablyHasNoMarkerStillRemovesOnce() = runBlocking {
        withServer(marker = fault(-506, "Method 'd.custom5' not defined"), listed = listOf("d.erase", "d.name")) { remote, methods ->
            assertEquals(SessionEraseOutcome.VerifiedRemoved(hash), remote.eraseFromSession(hash, name, directory))
            assertEquals(1, methods.count { it == "d.erase" })
        }
    }

    @Test fun anExplicitlyClearedMarkerRemovesOnce() = runBlocking {
        for (clear in listOf(value("0"), number(0))) withServer(marker = reply(clear)) { remote, methods ->
            assertEquals(SessionEraseOutcome.VerifiedRemoved(hash), remote.eraseFromSession(hash, name, directory))
            assertEquals(1, methods.count { it == "d.erase" })
        }
    }
}
