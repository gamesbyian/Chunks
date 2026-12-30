package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.BandwidthField
import io.github.gamesbyian.chunks.rpc.BandwidthTarget
import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import org.junit.Assert.*
import org.junit.Test

class PortableBandwidthSettingsTest {
    private val value = NativeBandwidth(NativeBandwidth.Limit(true, 1024),
        NativeBandwidth.Limit(false, 4096), NativeBandwidth.Alternate(false, 8192, 0, true), 1024)

    @Test fun exactRatesAndDormantValuesRoundTripSeparatelyByBackend() {
        val captured = PortableBandwidthSettings.capture(value)
        assertEquals(0L, requireNotNull(captured["upload-policy"]))
        assertEquals(4096L, requireNotNull(captured["upload-stored"]))
        val kind = requireNotNull(NativeSettingsGroup.section("qBittorrent", NativeSettingsGroup.Category.BANDWIDTH))
        val text = PortableNativeSettings.export(kind, captured)
        assertEquals(captured, PortableNativeSettings.parse(kind, text))
        assertNull(PortableNativeSettings.parse(requireNotNull(NativeSettingsGroup.section("Transmission", NativeSettingsGroup.Category.BANDWIDTH)), text))
        assertNull(PortableNativeSettings.parse(kind, text + "\nunknown=7"))
    }

    @Test fun reviewOnlyOneRepresentableLimitNeverDormantValueOrMode() {
        assertEquals(BandwidthField.UPLOAD to BandwidthTarget.Limit(8192L),
            PortableBandwidthSettings.review(value, "upload-policy", 8192))
        assertEquals(BandwidthField.DOWNLOAD to BandwidthTarget.Unlimited,
            PortableBandwidthSettings.review(value, "download-policy", 0))
        assertNull(PortableBandwidthSettings.review(value, "upload-policy", 1))
        assertNull(PortableBandwidthSettings.review(value, "upload-policy", 0))
        assertNull(PortableBandwidthSettings.review(value, "upload-stored", 8192))
        assertNull(PortableBandwidthSettings.review(value, "alternate-active", 1))
        assertNull(PortableBandwidthSettings.review(value, "alternate-download", 0))
    }

    @Test fun storedRatesRequireDisabledNormalLimitAndExplicitSupport() {
        val saved = value.copy(canStoreDisabledRate = true)
        assertEquals(BandwidthField.UPLOAD to BandwidthTarget.Stored(0),
            PortableBandwidthSettings.review(saved, "upload-stored", 0))
        assertEquals(BandwidthField.UPLOAD to BandwidthTarget.Stored(8192),
            PortableBandwidthSettings.review(saved, "upload-stored", 8192))
        assertNull(PortableBandwidthSettings.review(saved, "download-stored", 8192))
        assertNull(PortableBandwidthSettings.review(saved, "upload-stored", 4096))
        assertNull(PortableBandwidthSettings.review(saved, "upload-stored", 4000))
        assertNull(PortableBandwidthSettings.review(saved.copy(nativeStepBytes = null), "upload-stored", 8192))
    }

    @Test fun switchNeedsBothDestinationRatesAndMatchingZeroMeaning() {
        val active = value.copy(alternate = value.alternate!!.copy(enabled = true))
        val normal = PortableBandwidthSettings.capture(value)
        val alt = PortableBandwidthSettings.capture(active)
        assertEquals(true, PortableBandwidthSettings.mode(value, alt))
        assertEquals(false, PortableBandwidthSettings.mode(active, normal))
        assertNull(PortableBandwidthSettings.mode(active, alt))
        assertNull(PortableBandwidthSettings.mode(value, alt - "alternate-upload"))
        assertNull(PortableBandwidthSettings.mode(value, alt + ("alternate-zero-unlimited" to 0L)))
        assertNull(PortableBandwidthSettings.mode(active, normal + ("download-policy" to 0L)))
        assertNull(PortableBandwidthSettings.mode(active, normal - "upload-policy"))
        val current = value.copy(alternate = value.alternate!!.copy(uploadBytesPerSecond = 8192))
        assertNull(PortableBandwidthSettings.mode(current, alt))
        assertEquals(BandwidthField.ALTERNATE_UPLOAD to BandwidthTarget.Unlimited,
            PortableBandwidthSettings.review(current, "alternate-upload", 0, alt))
        assertNull(PortableBandwidthSettings.review(current, "alternate-upload", 0, alt - "alternate-zero-unlimited"))
        assertNull(PortableBandwidthSettings.review(current.copy(alternate = current.alternate!!.copy(zeroIsUnlimited = false)),
            "alternate-upload", 0, alt))
    }
}
