package io.github.gamesbyian.chunks.storage

import android.util.Xml
import org.xmlpull.v1.XmlPullParser

/** Reads DAV response rows once. Callers decide which href and evidence qualify for their operation. */
internal object WebDavProperties {
    private val successful = Regex("HTTP/[0-9.]+ 200(?: .*)?")

    class Response(
        val href: String, val hrefCount: Int, val typed: Boolean, val collection: Boolean,
        val size: Long?, val used: Long?, val available: Long?
    )

    private class Properties {
        var typed = false
        var collection = false
        var size: Long? = null
        private var quotas: MutableMap<Tag, Long?>? = null

        fun addQuota(tag: Tag, value: Long?) {
            val saved = quotas ?: mutableMapOf<Tag, Long?>().also { quotas = it }
            saved[tag] = if (tag in saved) null else value
        }

        fun quota(tag: Tag): Long? = quotas?.get(tag)

        fun accept(properties: Properties) {
            typed = typed || properties.typed
            collection = collection || properties.collection
            size = size ?: properties.size
            properties.quotas?.forEach(::addQuota)
        }
    }

    fun single(xml: ByteArray, strictTokens: Boolean = false): Response? {
        var only: Response? = null
        val complete = walk(xml, strictTokens) { row ->
            if (only != null) false else {
                only = row
                true
            }
        }
        return only?.takeIf { complete && it.hrefCount == 1 }
    }

    private enum class Tag {
        MULTISTATUS, RESPONSE, HREF, PROPSTAT, STATUS, PROP, TYPE, COLLECTION, SIZE, USED, AVAILABLE, OTHER;

        companion object {
            fun inside(parent: Tag?, name: String): Tag = when (parent) {
                null -> if (name == "multistatus") MULTISTATUS else OTHER
                MULTISTATUS -> if (name == "response") RESPONSE else OTHER
                RESPONSE -> when (name) {
                    "href" -> HREF
                    "propstat" -> PROPSTAT
                    else -> OTHER
                }
                PROPSTAT -> when (name) {
                    "status" -> STATUS
                    "prop" -> PROP
                    else -> OTHER
                }
                PROP -> when (name) {
                    "resourcetype" -> TYPE
                    "getcontentlength" -> SIZE
                    "quota-used-bytes" -> USED
                    "quota-available-bytes" -> AVAILABLE
                    else -> OTHER
                }
                TYPE -> if (name == "collection") COLLECTION else OTHER
                else -> OTHER
            }
        }
    }

    /** False when the caller has enough rows or strict collection inspection refuses the tokens. */
    fun walk(xml: ByteArray, strictTokens: Boolean = false, row: (Response) -> Boolean): Boolean {
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(xml.inputStream(), null)
        }
        val tags = ArrayList<Tag>()
        val text = StringBuilder()
        var href = ""
        var hrefCount = 0
        var propertyOk = false
        var observed = Properties()
        var pending = Properties()
        while (true) {
            when (if (strictTokens) parser.nextToken() else parser.next()) {
                XmlPullParser.END_DOCUMENT -> return true
                XmlPullParser.DOCDECL, XmlPullParser.ENTITY_REF -> return false
                XmlPullParser.START_TAG -> {
                    val parent = tags.lastOrNull()
                    if (strictTokens && parent != null && (parent == Tag.USED || parent == Tag.AVAILABLE))
                        pending.addQuota(parent, null)
                    val tag = if (parser.namespace == "DAV:") Tag.inside(parent, parser.name) else Tag.OTHER
                    tags += tag
                    text.clear()
                    when (tag) {
                        Tag.RESPONSE -> {
                            href = ""
                            hrefCount = 0
                            observed = Properties()
                        }
                        Tag.PROPSTAT -> {
                            propertyOk = false
                            pending = Properties()
                        }
                        Tag.TYPE -> pending.typed = true
                        Tag.COLLECTION -> pending.collection = true
                        else -> Unit
                    }
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> text.append(parser.text.orEmpty())
                XmlPullParser.END_TAG -> {
                    when (val tag = tags.removeAt(tags.lastIndex)) {
                        Tag.HREF -> {
                            href = text.toString().trim()
                            hrefCount++
                        }
                        Tag.STATUS -> propertyOk = successful.matches(text.toString().trim())
                        Tag.SIZE -> pending.size = text.toString().trim().toLongOrNull()?.takeIf { it >= 0 }
                        Tag.USED, Tag.AVAILABLE -> if (strictTokens) {
                            val digits = text.toString().trim()
                            pending.addQuota(tag, digits.takeIf { it.all { c -> c in '0'..'9' } }?.toLongOrNull())
                        }
                        Tag.PROPSTAT -> if (propertyOk) observed.accept(pending)
                        Tag.RESPONSE -> if (!row(Response(href, hrefCount, observed.typed, observed.collection,
                                observed.size, observed.quota(Tag.USED), observed.quota(Tag.AVAILABLE)))) return false
                        else -> Unit
                    }
                    text.clear()
                }
            }
        }
    }
}
