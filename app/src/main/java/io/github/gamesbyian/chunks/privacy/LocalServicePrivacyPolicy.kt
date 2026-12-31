package io.github.gamesbyian.chunks.privacy

import io.github.gamesbyian.chunks.l10n.tr

/** Shared service/presentation disclosure boundary. */
internal object LocalServicePrivacyPolicy {
    private val HIDDEN: String get() = tr("privacy.local_service_privacy_policy.transfer_activity_hidden_by_chunks_privacy_lock",
        "Transfer activity hidden by Chunks privacy lock.")

    fun notificationText(mode: TransferLockMode, rawStatus: String): String =
        if (mode == TransferLockMode.NEVER) rawStatus else HIDDEN

    /** The notification and its command share admission. Android's service timeout is separate. */
    fun mayStopFromNotification(mode: TransferLockMode): Boolean =
        mode == TransferLockMode.NEVER
}
