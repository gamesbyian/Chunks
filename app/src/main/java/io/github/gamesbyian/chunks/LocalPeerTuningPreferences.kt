package io.github.gamesbyian.chunks

import android.content.SharedPreferences
import io.github.gamesbyian.chunks.engine.LocalPeerTuning
import io.github.gamesbyian.chunks.engine.LocalSeedRotation

/** The stored Android peer policy. Keys and types match the existing local-engine preference file. */
internal object LocalPeerTuningPreferences {
    private val defaults = LocalPeerTuning()

    private enum class Number(val key: String, val value: (LocalPeerTuning) -> Int) {
        ATTEMPTS("peer-attempts", LocalPeerTuning::attempts),
        CONNECT_SECONDS("peer-connect-timeout", LocalPeerTuning::connectSeconds),
        IDLE_SECONDS("peer-idle-timeout", LocalPeerTuning::idleSeconds),
        ROTATION("peer-seed-rotation", { it.rotation.code }),
        QUEUE_SECONDS("peer-request-window", LocalPeerTuning::queueSeconds),
        WHOLE_SECONDS("peer-whole-window", LocalPeerTuning::wholeSeconds),
        KNOWN_PEERS("peer-list-running", LocalPeerTuning::knownPeers),
        PAUSED_PEERS("peer-list-paused", LocalPeerTuning::pausedPeers),
        INCOMING_REQUESTS("peer-max_allowed_in_request_queue", LocalPeerTuning::incomingRequests),
        OUTGOING_REQUESTS("peer-max_out_request_queue", LocalPeerTuning::outgoingRequests),
        PIECE_SECONDS("peer-piece_timeout", LocalPeerTuning::pieceSeconds),
        REQUEST_SECONDS("peer-request_timeout", LocalPeerTuning::requestSeconds),
        HANDSHAKE_SECONDS("peer-handshake_timeout", LocalPeerTuning::handshakeSeconds),
        INACTIVE_SECONDS("peer-inactivity_timeout", LocalPeerTuning::inactiveSeconds),
        UNCHOKE_SECONDS("peer-unchoke_interval", LocalPeerTuning::unchokeSeconds),
        OPTIMISTIC_SECONDS("peer-optimistic_unchoke_interval", LocalPeerTuning::optimisticSeconds),
        MINIMUM_KI_B("peer-minimumKiB", LocalPeerTuning::minimumKiB),
        MAXIMUM_KI_B("peer-maximumKiB", LocalPeerTuning::maximumKiB),
        BUFFER_FACTOR("peer-bufferFactor", LocalPeerTuning::bufferFactor),
        RECONNECT_SECONDS("peer-reconnectSeconds", LocalPeerTuning::reconnectSeconds),
        FAILURE_LIMIT("peer-failureLimit", LocalPeerTuning::failureLimit),
        PORT_FIRST("peer-portFirst", LocalPeerTuning::portFirst),
        PORT_LAST("peer-portLast", LocalPeerTuning::portLast),
        DSCP("peer-dscp", LocalPeerTuning::dscp),
        DHT_BYTES("peer-dhtBytes", LocalPeerTuning::dhtBytes),
    }

    private enum class Switch(val key: String, val value: (LocalPeerTuning) -> Boolean) {
        BALANCE("peer-balance", LocalPeerTuning::balance),
        PARTIAL_FIRST("peer-partial-first", LocalPeerTuning::partialFirst),
        RATE_BASED("peer-rate-slots", LocalPeerTuning::rateBased),
        STRICT_END_GAME("peer-strict-end-game", LocalPeerTuning::strictEndGame),
        GROUP_PIECES("peer-piece-grouping", LocalPeerTuning::groupPieces),
        COUNT_OVERHEAD("peer-countOverhead", LocalPeerTuning::countOverhead),
        LIMIT_LAN("peer-limitLan", LocalPeerTuning::limitLan),
    }

    fun read(preferences: SharedPreferences): LocalPeerTuning {
        fun number(field: Number) = preferences.getInt(field.key, field.value(defaults))
        fun switch(field: Switch) = preferences.getBoolean(field.key, field.value(defaults))
        return LocalPeerTuning(
            attempts = number(Number.ATTEMPTS),
            connectSeconds = number(Number.CONNECT_SECONDS),
            idleSeconds = number(Number.IDLE_SECONDS),
            balance = switch(Switch.BALANCE),
            partialFirst = switch(Switch.PARTIAL_FIRST),
            rateBased = switch(Switch.RATE_BASED),
            rotation = LocalSeedRotation.from(number(Number.ROTATION)),
            strictEndGame = switch(Switch.STRICT_END_GAME),
            groupPieces = switch(Switch.GROUP_PIECES),
            queueSeconds = number(Number.QUEUE_SECONDS),
            wholeSeconds = number(Number.WHOLE_SECONDS),
            knownPeers = number(Number.KNOWN_PEERS),
            pausedPeers = number(Number.PAUSED_PEERS),
            incomingRequests = number(Number.INCOMING_REQUESTS),
            outgoingRequests = number(Number.OUTGOING_REQUESTS),
            pieceSeconds = number(Number.PIECE_SECONDS),
            requestSeconds = number(Number.REQUEST_SECONDS),
            handshakeSeconds = number(Number.HANDSHAKE_SECONDS),
            inactiveSeconds = number(Number.INACTIVE_SECONDS),
            unchokeSeconds = number(Number.UNCHOKE_SECONDS),
            optimisticSeconds = number(Number.OPTIMISTIC_SECONDS),
            minimumKiB = number(Number.MINIMUM_KI_B),
            maximumKiB = number(Number.MAXIMUM_KI_B),
            bufferFactor = number(Number.BUFFER_FACTOR),
            reconnectSeconds = number(Number.RECONNECT_SECONDS),
            failureLimit = number(Number.FAILURE_LIMIT),
            portFirst = number(Number.PORT_FIRST),
            portLast = number(Number.PORT_LAST),
            dscp = number(Number.DSCP),
            dhtBytes = number(Number.DHT_BYTES),
            countOverhead = switch(Switch.COUNT_OVERHEAD),
            limitLan = switch(Switch.LIMIT_LAN),
        )
    }

    fun write(preferences: SharedPreferences, policy: LocalPeerTuning): Boolean = preferences.edit().apply {
        for (field in Number.entries) putInt(field.key, field.value(policy))
        for (field in Switch.entries) putBoolean(field.key, field.value(policy))
    }.commit()
}
