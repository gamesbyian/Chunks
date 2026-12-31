package io.github.gamesbyian.chunks.privacy

/** Shared service/presentation disclosure boundary. */
internal object LocalServicePrivacyPolicy {
    private const val HIDDEN = "Transfer activity hidden by Chunks privacy lock."

    fun notificationText(mode: TransferLockMode, rawStatus: String): String =
        if (mode == TransferLockMode.NEVER) rawStatus else HIDDEN

    /** The notification and its command share admission. Android's service timeout is separate. */
    fun mayStopFromNotification(mode: TransferLockMode): Boolean =
        mode == TransferLockMode.NEVER
}
