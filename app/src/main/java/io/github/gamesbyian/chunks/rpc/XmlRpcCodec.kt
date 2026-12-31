package io.github.gamesbyian.chunks.rpc

import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Strict, bounded-use XML-RPC codec. No DTD/entity expansion, no dynamic class decoding.
 * Does not retry or issue RPC commands; transport controls the maximum response size.
 */
object XmlRpcCodec {
    private val validMethod = Regex("[A-Za-z0-9_.]+")
    // The total response cap is insufficient for deeply nested or very wide
    // syntactically valid XML. Bound each element before retaining it and
    // bound the typed values again while interpreting the complete response.
    private const val MAX_XML_ELEMENT_DEPTH = 48
    private const val MAX_XML_ELEMENTS = 250_000
    private const val MAX_ARRAY_ENTRIES = 12_000
    private const val MAX_STRUCT_MEMBERS = 4_096
    private const val MAX_RPC_VALUE_NODES = 150_000
    private const val MAX_TEXT_FIELD_LENGTH = 262_144


    fun request(method: String, parameters: List<Any> = emptyList()): String {
        require(validMethod.matches(method)) { tr("rpc.xml_rpc_codec.invalid_rpc_method_name", "Invalid RPC method name") }
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
            append("<methodCall><methodName>").append(method).append("</methodName><params>")
            for (parameter in parameters) {
                append("<param>")
                appendValue(parameter)
                append("</param>")
            }
            append("</params></methodCall>")
        }
    }

    private fun StringBuilder.appendValue(value: Any) {
        append("<value>")
        when (value) {
            is ByteArray -> {
                require(value.size <= TorrentMetainfoReader.MAX_BYTES) { tr("rpc.xml_rpc_codec.binary_rpc_payload_exceeds_10_mib",
                    "Binary RPC payload exceeds 10 MiB") }
                append("<base64>").append(java.util.Base64.getEncoder().encodeToString(value)).append("</base64>")
            }
            is String -> {
                append("<string>")
                appendEscaped(value)
                append("</string>")
            }
            is Int, is Long -> append("<i8>").append(value).append("</i8>")
            is Boolean -> append("<boolean>").append(if (value) '1' else '0').append("</boolean>")
            is Map<*, *> -> {
                append("<struct>")
                for ((name, member) in value) {
                    append("<member><name>")
                    appendEscaped(name as String)
                    append("</name>")
                    appendValue(requireNotNull(member))
                    append("</member>")
                }
                append("</struct>")
            }
            is List<*> -> {
                append("<array><data>")
                for (member in value) appendValue(requireNotNull(member))
                append("</data></array>")
            }
            else -> throw IllegalArgumentException(tr("rpc.xml_rpc_codec.unsupported_xml_rpc_value_type", "Unsupported XML-RPC value type"))
        }
        append("</value>")
    }

    /**
     * Escapes a parameter for XML 1.0 text. A literal CR would be normalized to LF by the
     * server's XML parser, silently altering names/paths, so it is sent as a character
     * reference. Characters that XML 1.0 cannot represent (NUL/C0 controls, lone surrogates,
     * U+FFFE/U+FFFF) are refused locally rather than producing a request the server rejects.
     */
    private fun StringBuilder.appendEscaped(text: String) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '&' -> append("&amp;")
                c == '<' -> append("&lt;")
                c == '>' -> append("&gt;")
                c == '"' -> append("&quot;")
                c == '\'' -> append("&apos;")
                c == '\r' -> append("&#13;")
                c == '\n' || c == '\t' -> append(c)
                c.code < 0x20 -> throw IllegalArgumentException(tr("rpc.xml_rpc_codec.control_character_in_rpc_parameter",
                    "Control character in RPC parameter"))
                Character.isHighSurrogate(c) -> {
                    require(i + 1 < text.length && Character.isLowSurrogate(text[i + 1])) {
                        tr("rpc.xml_rpc_codec.invalid_unicode_in_rpc_parameter", "Invalid Unicode in RPC parameter")
                    }
                    append(c).append(text[i + 1]); i++
                }
                Character.isLowSurrogate(c) || c == '\uFFFE' || c == '\uFFFF' ->
                    throw IllegalArgumentException(tr("rpc.xml_rpc_codec.invalid_unicode_in_rpc_parameter",
                        "Invalid Unicode in RPC parameter"))
                else -> append(c)
            }
            i++
        }
    }

    fun response(xml: String): Any? {
        require(xml.length <= 4_194_304) { tr("rpc.xml_rpc_codec.rpc_response_too_large", "RPC response too large") }
        // Vendor SAX controls vary. XML document declarations and custom entities
        // are refused before the parser receives them on any platform.
        require(!xml.contains("<!DOCTYPE") && !xml.contains("<!ENTITY")) {
            tr("rpc.xml_rpc_codec.xml_document_declarations_and_entities_are_not",
                "XML document declarations and entities are not permitted")
        }
        val root = parseElements(xml)
        require(root.tagName == "methodResponse") { tr("rpc.xml_rpc_codec.invalid_xml_rpc_response", "Invalid XML-RPC response") }
        val budget = intArrayOf(0)
        val result = root.children().singleOrNull()
        require(result != null) { tr("rpc.xml_rpc_codec.expected_one_xml_rpc_result", "Expected one XML-RPC result") }
        if (result.tagName == "fault") {
            val map = readValue(singleChild(result, "value"), 0, budget) as? Map<*, *>
                ?: error(tr("rpc.xml_rpc_codec.invalid_rpc_fault", "Invalid RPC fault"))
            val code = map["faultCode"] as? Long ?: error(tr("rpc.xml_rpc_codec.missing_rpc_fault_code", "Missing RPC fault code"))
            val message = map["faultString"] as? String ?: error(tr("rpc.xml_rpc_codec.missing_rpc_fault_message",
                "Missing RPC fault message"))
            throw RpcFault(code.toString(), message)
        }
        require(result.tagName == "params") { tr("rpc.xml_rpc_codec.invalid_rpc_result", "Invalid RPC result") }
        return readValue(singleChild(singleChild(result, "param"), "value"), 0, budget)
    }

    /** Only immediate text and element children are needed to interpret an XML-RPC response. */
    private class Element(val tagName: String) {
        private var nodes: MutableList<Element>? = null
        private var text: StringBuilder? = null
        private var mixedText = false
        private val keepText = tagName in scalarTags
        val elements: List<Element> get() = nodes.orEmpty()

        fun addChild(child: Element) {
            val children = nodes ?: ArrayList<Element>(1).also { nodes = it }
            children.add(child)
        }

        fun appendText(chars: CharArray, start: Int, length: Int) {
            if (keepText) {
                val value = text ?: StringBuilder(length).also { text = it }
                value.append(chars, start, length)
            } else if (!mixedText) {
                for (index in start until start + length) {
                    if (!chars[index].isWhitespace()) {
                        mixedText = true
                        break
                    }
                }
            }
        }

        fun children(): List<Element> {
            require(!mixedText && text?.isBlank() != false) { tr("rpc.xml_rpc_codec.mixed_text_in_xml_rpc_container",
                "Mixed text in XML-RPC container") }
            return elements
        }

        fun textOnly(): String {
            require(elements.isEmpty()) { tr("rpc.xml_rpc_codec.nested_markup_in_xml_rpc_scalar", "Nested markup in XML-RPC scalar") }
            return text?.toString().orEmpty()
        }
    }

    private val scalarTags = setOf(
        "value", "name", "string", "dateTime.iso8601", "base64", "int", "i4", "i8", "boolean", "double", "nil"
    )

    /** Retain bounded elements in one parse and interpret values only once the XML is complete. */
    private fun parseElements(xml: String): Element {
        val factory = SAXParserFactory.newInstance()
        factory.isNamespaceAware = false
        try { factory.isXIncludeAware = false }
        catch (_: UnsupportedOperationException) { /* XInclude is disabled by default. */ }
        for ((name, enabled) in listOf(
            "http://apache.org/xml/features/disallow-doctype-decl" to true,
            "http://xml.org/sax/features/external-general-entities" to false,
            "http://xml.org/sax/features/external-parameter-entities" to false
        )) {
            try { factory.setFeature(name, enabled) }
            catch (_: javax.xml.parsers.ParserConfigurationException) { }
            catch (_: org.xml.sax.SAXException) { }
        }
        var root: Element? = null
        val stack = ArrayList<Element>(MAX_XML_ELEMENT_DEPTH)
        val handler = object : DefaultHandler() {
            var count = 0
            override fun startElement(
                uri: String?, localName: String?, qName: String?, attributes: Attributes?
            ) {
                if (stack.size == MAX_XML_ELEMENT_DEPTH)
                    throw SAXException(tr("rpc.xml_rpc_codec.xml_rpc_response_structure_limit_exceeded",
                        "XML-RPC response structure limit exceeded"))
                if (++count > MAX_XML_ELEMENTS) throw ElementBudgetExceeded()
                val element = Element(qName.orEmpty())
                val parent = stack.lastOrNull()
                if (parent == null) root = element else parent.addChild(element)
                stack.add(element)
            }
            override fun characters(ch: CharArray, start: Int, length: Int) {
                stack.lastOrNull()?.appendText(ch, start, length)
            }
            override fun ignorableWhitespace(ch: CharArray, start: Int, length: Int) = characters(ch, start, length)

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                stack.removeAt(stack.lastIndex)
            }
        }
        try {
            factory.newSAXParser().parse(InputSource(StringReader(xml)), handler)
        } catch (failure: SAXException) {
            // Some platform parsers wrap handler exceptions; match the marker too.
            if (failure is ElementBudgetExceeded || failure.message?.contains(ELEMENT_BUDGET) == true)
                throw XmlRpcSizeLimitExceeded(tr("rpc.xml_rpc_codec.xml_rpc_response_has_too_many_elements",
                    "XML-RPC response has too many elements"), failure)
            throw IllegalArgumentException(tr("rpc.xml_rpc_codec.malformed_or_oversized_xml_rpc_structure",
                "Malformed or oversized XML-RPC structure"), failure)
        }
        return requireNotNull(root) { tr("rpc.xml_rpc_codec.missing_xml_rpc_response", "Missing XML-RPC response") }
    }

    private fun readValue(element: Element, depth: Int, budget: IntArray): Any? {
        require(depth <= MAX_XML_ELEMENT_DEPTH) { tr("rpc.xml_rpc_codec.xml_rpc_value_nesting_too_deep", "XML-RPC value nesting too deep") }
        budget[0]++
        if (budget[0] > MAX_RPC_VALUE_NODES) throw XmlRpcSizeLimitExceeded(tr("rpc.xml_rpc_codec.too_many_xml_rpc_values",
            "Too many XML-RPC values"))
        if (element.elements.isEmpty()) return boundedText(element.textOnly())
        // A second type, mixed text, or nested scalar markup cannot be ignored:
        // doing so can turn a malformed inventory into a successful partial read.
        val typed = element.children().singleOrNull()
        require(typed != null) { tr("rpc.xml_rpc_codec.expected_one_xml_rpc_value_type", "Expected one XML-RPC value type") }
        return when (typed.tagName) {
            "string", "dateTime.iso8601" -> boundedText(typed.textOnly())
            "base64" -> {
                val text = typed.textOnly()
                val encoded = if (text.any { it.isWhitespace() }) text.filterNot { it.isWhitespace() } else text
                require(encoded.length <= 2_796_204) { tr("rpc.xml_rpc_codec.binary_rpc_response_exceeds_2_mib",
                    "Binary RPC response exceeds 2 MiB") }
                val bytes = java.util.Base64.getDecoder().decode(encoded)
                require(bytes.size <= 2_097_152) { tr("rpc.xml_rpc_codec.binary_rpc_response_exceeds_2_mib",
                    "Binary RPC response exceeds 2 MiB") }
                bytes
            }
            "int", "i4", "i8" -> typed.textOnly().trim().toLong()
            "boolean" -> when (typed.textOnly().trim()) {
                "1" -> true
                "0" -> false
                else -> error(tr("rpc.xml_rpc_codec.invalid_xml_rpc_boolean", "Invalid XML-RPC boolean"))
            }
            "double" -> typed.textOnly().trim().toDouble()
            "nil" -> {
                require(typed.textOnly().isBlank()) { tr("rpc.xml_rpc_codec.invalid_xml_rpc_nil", "Invalid XML-RPC nil") }
                null
            }
            "array" -> {
                val entries = singleChild(typed, "data").children()
                require(entries.all { it.tagName == "value" }) { tr("rpc.xml_rpc_codec.invalid_xml_rpc_array_entry",
                    "Invalid XML-RPC array entry") }
                if (entries.size > MAX_ARRAY_ENTRIES) throw XmlRpcSizeLimitExceeded(tr("rpc.xml_rpc_codec.xml_rpc_array_too_large",
                    "XML-RPC array too large"))
                entries.map { readValue(it, depth + 1, budget) }
            }
            "struct" -> {
                val members = typed.children()
                require(members.all { it.tagName == "member" }) { tr("rpc.xml_rpc_codec.invalid_xml_rpc_struct_member",
                    "Invalid XML-RPC struct member") }
                require(members.size <= MAX_STRUCT_MEMBERS) { tr("rpc.xml_rpc_codec.xml_rpc_struct_too_large", "XML-RPC struct too large") }
                val decoded = linkedMapOf<String, Any?>()
                for (member in members) {
                    val fields = member.children()
                    require(fields.size == 2 && fields.count { it.tagName == "name" } == 1 &&
                        fields.count { it.tagName == "value" } == 1) { tr("rpc.xml_rpc_codec.invalid_struct_member",
                            "Invalid struct member") }
                    val name = fields.single { it.tagName == "name" }.textOnly()
                    require(name.length <= 256) { tr("rpc.xml_rpc_codec.xml_rpc_struct_key_too_long", "XML-RPC struct key too long") }
                    require(!decoded.containsKey(name)) { tr("rpc.xml_rpc_codec.duplicate_xml_rpc_struct_key",
                        "Duplicate XML-RPC struct key") }
                    decoded[name] = readValue(
                        fields.single { it.tagName == "value" },
                        depth + 1, budget
                    )
                }
                decoded
            }
            else -> error(tr("rpc.xml_rpc_codec.unsupported_xml_rpc_response_type",
                "Unsupported XML-RPC response type: {tagName}",
                typed.tagName))
        }
    }

    private fun boundedText(value: String): String {
        require(value.length <= MAX_TEXT_FIELD_LENGTH) { tr("rpc.xml_rpc_codec.xml_rpc_string_too_large", "XML-RPC string too large") }
        return value
    }

    private fun singleChild(parent: Element, tag: String): Element {
        val child = parent.children().singleOrNull()
        require(child?.tagName == tag) { tr("rpc.xml_rpc_codec.expected_one_xml_rpc", "Expected one XML-RPC {tag}", tag) }
        return child!!
    }
}

class RpcFault(val code: String, message: String) : Exception(message)

/**
 * rTorrent's reply for an exact-hash command on a torrent it does not have.
 * Legacy xmlrpc-c builds answer -501 "Could not find info-hash."; modern
 * tinyxml2 builds (0.15+) answer -500 "invalid parameters: info-hash not
 * found". The message is checked too, so no other -500/-501 fault (or an
 * unknown method, -506/-32601) is ever read as proof of absence.
 */
internal fun RpcFault.isUnknownInfoHash(): Boolean {
    val text = message.orEmpty().lowercase()
    return (code == "-501" && "could not find info-hash" in text) ||
        (code == "-500" && "info-hash not found" in text)
}

/**
 * A well-formed reply exceeded a wide-but-shallow budget (total elements, values,
 * array entries). Distinct from hostile nesting so callers can switch to a
 * paged read instead of failing; still an IllegalArgumentException for callers
 * that treat every refused reply alike.
 */
class XmlRpcSizeLimitExceeded(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

// Matched against a parser exception below, so it is never translated.
private const val ELEMENT_BUDGET = "XML-RPC element budget exceeded"
private class ElementBudgetExceeded : SAXException(ELEMENT_BUDGET)
