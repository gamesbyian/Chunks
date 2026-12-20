package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.PortableNativeSettings.Client
import io.github.gamesbyian.chunks.rpc.ClientSeedingLimitEditor
import io.github.gamesbyian.chunks.rpc.NativeSeedingLimits
import io.github.gamesbyian.chunks.rpc.SeedingLimitField
import io.github.gamesbyian.chunks.rpc.SeedingLimitTarget
import java.math.BigDecimal

/** A stored value has its own review and cannot switch on a limit. Never import an action. */
internal object PortableSeedingLimits {
    fun client(kind: String) = when (kind) {
        "Transmission" -> Client.TRANSMISSION_SEEDING
        "qBittorrent" -> Client.QBITTORRENT_SEEDING
        "Deluge" -> Client.DELUGE_SEEDING
        else -> null
    }

    const val RATIO = "ratio-hundredths"
    const val TIME = "seeding-minutes"
    const val IDLE = "idle-minutes"
    const val STORED_RATIO = "stored-ratio-hundredths"
    const val STORED_IDLE = "stored-idle-minutes"
    const val OFF = -1L

    fun capture(limits: NativeSeedingLimits): Map<String, Long> = buildMap {
        limits.ratio?.let { ratio ->
            val value = ratio.value
            if (!ratio.enabled) put(RATIO, OFF)
            if (value.signum() > 0 && value <= ClientSeedingLimitEditor.MAX_RATIO &&
                value.stripTrailingZeros().scale() <= 2) {
                val hundredths = value.movePointRight(2).longValueExact()
                if (ratio.enabled) put(RATIO, hundredths)
                else if (limits.storesDisabledLimits) put(STORED_RATIO, hundredths)
            }
        }
        fun minutes(key: String, limit: NativeSeedingLimits.Minutes?) {
            if (limit == null) return
            if (!limit.enabled) put(key, OFF)
            else if (limit.minutes in 1..ClientSeedingLimitEditor.MAX_MINUTES) put(key, limit.minutes)
        }
        minutes(TIME, limits.seedingMinutes)
        minutes(IDLE, limits.idleMinutes)
        if (limits.storesDisabledLimits && limits.idleMinutes?.enabled == false) limits.idleMinutes.minutes.takeIf {
            it in 1..ClientSeedingLimitEditor.MAX_MINUTES
        }?.let { put(STORED_IDLE, it) }
    }

    fun review(limits: NativeSeedingLimits, key: String, value: Long): Pair<SeedingLimitField, SeedingLimitTarget>? {
        val field = when (key) {
            RATIO, STORED_RATIO -> SeedingLimitField.RATIO
            TIME -> SeedingLimitField.SEEDING_TIME
            IDLE, STORED_IDLE -> SeedingLimitField.IDLE_TIME
            else -> return null
        }
        if (key !in capture(limits)) return null
        val target = when {
            key == STORED_RATIO -> SeedingLimitTarget.Ratio(BigDecimal.valueOf(value, 2), keepOff = true)
            key == STORED_IDLE -> SeedingLimitTarget.Minutes(value, keepOff = true)
            value == OFF -> SeedingLimitTarget.Off
            key == RATIO -> SeedingLimitTarget.Ratio(BigDecimal.valueOf(value, 2))
            else -> SeedingLimitTarget.Minutes(value)
        }
        if (ClientSeedingLimitEditor.representable(limits, field, target) != null ||
            ClientSeedingLimitEditor.satisfies(limits, field, target)) return null
        return field to target
    }
}
