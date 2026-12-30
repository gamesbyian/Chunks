package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat

/** The single Android SEND item offered to Add or Create, before either feature opens a document. */
internal sealed interface SharedAndroidItem {
    class One(val stream: Uri?, val clip: ClipData.Item?) : SharedAndroidItem {
        val uri get() = stream ?: clip?.uri
    }

    enum class Refusal : SharedAndroidItem { MULTIPLE, CONFLICTING, MALFORMED }

    companion object {
        fun read(intent: Intent): SharedAndroidItem {
            return try {
                val clip = intent.clipData
                if (clip != null && clip.itemCount != 1) return Refusal.MULTIPLE
                val item = clip?.getItemAt(0)
                val stream = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                if (intent.hasExtra(Intent.EXTRA_STREAM) && stream == null) return Refusal.MALFORMED
                val clipUri = item?.uri
                if (stream != null && clipUri != null && stream != clipUri) return Refusal.CONFLICTING
                One(stream, item)
            } catch (_: RuntimeException) {
                Refusal.MALFORMED
            }
        }
    }
}
