package io.nekohasekai.sagernet.support

import io.nekohasekai.sagernet.database.DataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Background queue for outgoing client chat messages. Survives the lifetime of
 * the [io.nekohasekai.sagernet.SagerNet] application — kept process-wide so a
 * message keeps retrying even if the user closes the chat screen.
 *
 * Sends are tied to the currently active Yggdrasil address: the server keys
 * conversations on the source IPv6 of the connection, so retrying a message
 * after the user switched profiles would file it under the wrong thread.
 * Messages queued for an address that is not currently active simply wait
 * (in the per-address JSONL file) until the user comes back to that profile.
 */
object SupportSendQueue {

    private const val RETRY_DELAY_MS = 10_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var workerJob: Job? = null

    /** Emits the `ts` of every message that just transitioned to sent=true. */
    private val _sent = MutableSharedFlow<Long>(extraBufferCapacity = 32)
    val sent: SharedFlow<Long> = _sent

    @Synchronized
    fun ensureRunning() {
        if (workerJob?.isActive == true) return
        workerJob = scope.launch { workerLoop() }
    }

    private suspend fun workerLoop() {
        while (currentCoroutineContext().isActive) {
            val address = DataStore.activeYggAddress.orEmpty()
            if (address.isBlank()) {
                // Nothing to do — VPN is off or no Yggdrasil active.
                return
            }
            val pending = SupportChatStore.load(address).filter { it.fromClient && !it.sent }
            if (pending.isEmpty()) return

            for (msg in pending) {
                deliver(address, msg)
                if (!currentCoroutineContext().isActive) return
                if (DataStore.activeYggAddress.orEmpty() != address) {
                    // Active address changed mid-run — bail; remaining messages
                    // will retry when the user returns to this profile.
                    return
                }
            }
        }
    }

    private suspend fun deliver(address: String, msg: SupportMessage) {
        while (currentCoroutineContext().isActive) {
            // Stop if the user switched away from this address — leftover
            // unsent stays in the per-address file for later.
            if (DataStore.activeYggAddress.orEmpty() != address) return

            val supportAddr = DataStore.supportAddress.orEmpty()
            if (supportAddr.isBlank()) {
                delay(RETRY_DELAY_MS)
                continue
            }
            val result = SupportTicketSender.sendChatMessage(supportAddr, msg.text)
            if (result.isSuccess) {
                SupportChatStore.markSent(address, msg.ts)
                _sent.tryEmit(msg.ts)
                return
            }
            delay(RETRY_DELAY_MS)
        }
    }
}
