package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.BandwidthField
import io.github.gamesbyian.chunks.rpc.BandwidthTarget
import io.github.gamesbyian.chunks.rpc.ClientBandwidthEditor
import io.github.gamesbyian.chunks.rpc.NativeBandwidth

/** Exact configured rates and dormant values; mode is comparison only. */
internal object PortableBandwidthSettings {
    fun client(kind: String) = when (kind) {
        "rTorrent" -> PortableNativeSettings.Client.RTORRENT_BANDWIDTH
        "Transmission" -> PortableNativeSettings.Client.TRANSMISSION_BANDWIDTH
        "qBittorrent" -> PortableNativeSettings.Client.QBITTORRENT_BANDWIDTH
        "Deluge" -> PortableNativeSettings.Client.DELUGE_BANDWIDTH
        else -> null
    }

    fun capture(value: NativeBandwidth): Map<String, Long> = buildMap {
        fun normal(key: String, limit: NativeBandwidth.Limit) {
            if (limit.bytesPerSecond >= 0) {
                put("$key-stored", limit.bytesPerSecond)
                if (!limit.enabled || limit.bytesPerSecond > 0)
                    put("$key-policy", if (limit.enabled) limit.bytesPerSecond else 0)
            }
        }
        normal("download", value.download)
        normal("upload", value.upload)
        value.alternate?.let {
            if (it.downloadBytesPerSecond >= 0) put("alternate-download", it.downloadBytesPerSecond)
            if (it.uploadBytesPerSecond >= 0) put("alternate-upload", it.uploadBytesPerSecond)
            put("alternate-active", if (it.enabled) 1 else 0)
            put("alternate-zero-unlimited", if (it.zeroIsUnlimited) 1 else 0)
        }
        value.nativeStepBytes?.takeIf { it > 0 }?.let { put("native-step", it) }
    }

    fun review(value: NativeBandwidth, key: String, bytes: Long): Pair<BandwidthField, BandwidthTarget>? {
        if (bytes < 0 || value.nativeStepBytes?.let { it <= 0 } == true) return null
        val field = when (key) {
            "download-policy", "download-stored" -> BandwidthField.DOWNLOAD
            "upload-policy", "upload-stored" -> BandwidthField.UPLOAD
            // Zero has different semantics across alternate-mode implementations. Only a
            // finite positive imported alternate cap can be prefilled in an existing review.
            "alternate-download" -> BandwidthField.ALTERNATE_DOWNLOAD.takeIf { bytes > 0 }
            "alternate-upload" -> BandwidthField.ALTERNATE_UPLOAD.takeIf { bytes > 0 }
            else -> null
        } ?: return null
        val target = when {
            key.endsWith("-stored") -> BandwidthTarget.Stored(bytes)
            bytes == 0L -> BandwidthTarget.Unlimited
            else -> BandwidthTarget.Limit(bytes)
        }
        if (ClientBandwidthEditor.representable(value, field, target) != null ||
            ClientBandwidthEditor.satisfies(value, field, target)) return null
        return field to target
    }
}
