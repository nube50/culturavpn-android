package io.nekohasekai.sagernet.support

data class SupportMessage(
    val ts: Long,
    val fromClient: Boolean,
    val text: String,
    /**
     * For client-originated messages: `false` until the server has acknowledged
     * the POST. The send queue retries on failure, then marks as `true`.
     * Operator messages (received via /chat/poll) are always `true`.
     */
    val sent: Boolean = true,
)
