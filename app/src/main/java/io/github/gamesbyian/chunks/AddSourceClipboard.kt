package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context

/** Reads a single foreground clipboard item for Add without opening documents or contacting links. */
internal object AddSourceClipboard {
    private const val MAX_BROWSER_CODE_LENGTH = 140_000

    /** Automatic prefill only considers text/URI clipboard types. The draft owner still validates the source. */
    fun suggestion(context: Context): String? = readOne(context) { item, description ->
        if (description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) ||
            description.hasMimeType(ClipDescription.MIMETYPE_TEXT_URILIST) ||
            description.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML))
            exactSource(item.text?.toString(), item.uri?.toString()) else null
    }

    /** Local's explicit text input can include an entire browser definition. */
    fun localText(context: Context): String? = readOne(context) { item, _ ->
        item.text?.takeIf { it.length <= MAX_BROWSER_CODE_LENGTH }?.toString()?.trim()
    }

    /** Remote Add accepts literal pasted text or a single network link from Android's URI field. */
    fun remoteText(context: Context): String? = readOne(context) { item, _ ->
        exactSource(item.text?.toString(), item.uri?.toString(), allowHttp = true)
    }

    private inline fun readOne(
        context: Context, read: (ClipData.Item, ClipDescription) -> String?
    ): String? = try {
        val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
        if (clip != null && clip.itemCount == 1) read(clip.getItemAt(0), clip.description) else null
    } catch (_: RuntimeException) { null }

    /**
     * Both fields on one Android ClipData.Item are independently asserted
     * representations. If they disagree, the clipboard is ambiguous. Never
     * let a text magnet override a different URI (including content://) or
     * silently replace a private tracker token on the same infohash.
     * Normalize the admitted magnet and HTTPS scheme spellings for comparison.
     * The Add draft still validates the entire candidate.
     */
    internal fun exactSource(text: String?, uri: String?, allowHttp: Boolean = false): String? {
        val textValue = text?.trim()
        val uriValue = uri?.trim()
        return when {
            textValue != null && uriValue != null -> {
                fun canonical(value: String) = AddSourceScheme.from(value)
                    ?.takeUnless { it == AddSourceScheme.HTTP }?.canonical(value) ?: value
                val exact = canonical(textValue)
                exact.takeIf { it == canonical(uriValue) }
            }
            textValue != null -> textValue
            uriValue != null -> uriValue.takeIf {
                AddSourceScheme.MAGNET.matches(it) || AddSourceScheme.HTTPS.matches(it) ||
                    allowHttp && AddSourceScheme.HTTP.matches(it)
            }
            else -> null
        }
    }
}
