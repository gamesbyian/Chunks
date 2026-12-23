package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URI
import java.nio.ByteBuffer
import javax.xml.parsers.SAXParserFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/** Vendor WebUI AJAX inventory only. No App Access, saved account, Add or command authority. */
internal object BitCometInventory {
    private const val PATH = "/panel/task_list_xml"
    private const val MAX_BYTES = 524288
    private const val MAX_TASKS = 256
    class Task(val name: String, val hash: String, val size: Long, val running: Boolean,
               val downloadedBytes: Long?, val progressPermille: Int?)
    class Report(val tasks: List<Task>, val others: Int)

    fun endpoint(raw: String): URI {
        val root = try { URI(raw) } catch (_: Exception) { throw IOException("Invalid WebUI address") }
        require(root.rawPath in setOf("", "/") && root.rawQuery == null && root.rawFragment == null &&
            root.rawUserInfo == null && !root.host.isNullOrBlank() && root.port != 0 && root.port <= 65535)
        val loopback = root.host in setOf("127.0.0.1", "localhost", "[::1]")
        require(root.scheme == "https" || root.scheme == "http" && loopback)
        return root.resolve(PATH)
    }

    suspend fun inspect(credentials: RemoteCredentials): Report = withContext(Dispatchers.IO) {
        val url = endpoint(credentials.endpoint).toURL()
        require(credentials.password.length in 1..512)
        var authorization: String? = null
        for (attempt in 0..1) {
            currentCoroutineContext().ensureActive()
            val connection = ClientTrusts.secure(url.openConnection() as HttpURLConnection, credentials.username)
            try {
                connection.connectTimeout = 8_000
                connection.readTimeout = 15_000
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("Accept", "text/xml")
                authorization?.let { connection.setRequestProperty("Authorization", it) }
                val code = connection.responseCode
                if (attempt == 0) {
                    require(code == 401)
                    val challenges = connection.headerFields.entries.filter {
                        it.key?.equals("WWW-Authenticate", ignoreCase = true) == true
                    }.flatMap { it.value.orEmpty() }
                    authorization = HttpRpcAuthorization.fromChallenge(challenges, credentials, "GET", PATH)
                } else {
                    require(code == 200 && connection.contentType?.substringBefore(';')?.trim() == "text/xml")
                    val bytes = connection.inputStream.use { it.readAtMost(MAX_BYTES + 1) }
                    currentCoroutineContext().ensureActive()
                    return@withContext parse(bytes)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                throw TransportFailure.wrap("Could not confirm BitComet inventory", failure)
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("No authenticated inventory")
    }

    fun parse(bytes: ByteArray): Report {
        require(bytes.size in 1..MAX_BYTES)
        val xml = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        // Parse characters only. Reject all DTD, entity declaration and CDATA syntax before SAX.
        require("<!" !in xml && '\u0000' !in xml)
        val handler = InventoryHandler()
        try {
            SAXParserFactory.newInstance().apply { isNamespaceAware = false }.newSAXParser()
                .parse(InputSource(StringReader(xml)), handler)
            return handler.report()
        } catch (_: Exception) {
            // Never propagate parser messages containing private text, URLs or field values.
            throw IOException("Unsupported or incomplete BitComet inventory")
        }
    }

    private class InventoryHandler : DefaultHandler() {
        private val path = mutableListOf<String>()
        private val text = StringBuilder()
        private val totals = mutableMapOf<String, String>()
        private val fields = mutableMapOf<String, String>()
        private val ids = mutableSetOf<Long>()
        private val hashes = mutableSetOf<String>()
        private val jobs = mutableListOf<Task>()
        private var elements = 0
        private var other = 0

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException()
        override fun processingInstruction(target: String?, data: String?) = throw SAXException()

        override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
            require(++elements <= 16384 && attributes.length == 0 && qName.length in 1..64 && ':' !in qName)
            when (path.size) {
                0 -> require(qName == "task_list")
                1 -> if (qName == "task") {
                    require(ids.size < MAX_TASKS)
                    fields.clear()
                } else require(qName in setOf("up_time", "running_task_num", "total_task_num", "down_rate", "up_rate"))
                2 -> require(path.last() == "task" && qName != "task")
                3 -> require(path.last() == "trackers" && qName == "URL")
                else -> throw SAXException()
            }
            text.setLength(0)
            path.add(qName)
        }

        override fun characters(chars: CharArray, start: Int, length: Int) {
            if (path.size == 2 && path.last() != "task" || path.size == 3 && path.last() in retained) {
                require(text.length + length <= 2048)
                text.append(chars, start, length)
            }
        }

        override fun endElement(uri: String?, localName: String?, qName: String) {
            require(path.removeAt(path.lastIndex) == qName)
            when {
                path.size == 1 && qName == "task" -> finishTask()
                path.size == 1 -> require(totals.put(qName, text.toString()) == null)
                path.size == 2 && qName in retained -> require(fields.put(qName, text.toString()) == null)
            }
            text.setLength(0)
        }

        private fun finishTask() {
            val id = fields.getValue("id").toLong()
            require(id > 0 && ids.add(id))
            when (fields.getValue("type")) {
                "BT" -> Unit
                "HTTP", "FTP" -> { other++; return }
                else -> throw SAXException()
            }
            val hash = fields.getValue("infohash").lowercase()
            require(hash.matches(Regex("[0-9a-f]{40}")) && hash.any { it != '0' } && hashes.add(hash))
            require(fields.getValue("infohash_v2") == "0".repeat(64))
            val name = fields.getValue("name")
            require(name.isNotBlank() && name.none { it.isISOControl() || it.category in setOf(
                CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR) })
            val size = fields.getValue("size").toLong()
            require(size > 0)
            // Optional WebUI 2.23.1 counters. Traffic does not prove completed or verified payload.
            fun counter(key: String) = fields[key]?.takeIf { value -> value.all { it in '0'..'9' } }?.toLongOrNull()
            jobs.add(Task(name, hash, size, fields.getValue("state") == "running", counter("bytes_downloaded"),
                counter("progress_permillage")?.takeIf { it in 0..1000 }?.toInt()))
        }

        fun report(): Report {
            require(totals.getValue("total_task_num").toInt() == ids.size &&
                totals.getValue("running_task_num").toInt() in 0..ids.size)
            return Report(jobs.toList(), other)
        }

        private val retained = setOf("type", "id", "size", "name", "state", "infohash", "infohash_v2",
            "bytes_downloaded", "progress_permillage")
    }
}
