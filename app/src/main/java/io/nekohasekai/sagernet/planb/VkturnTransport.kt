package io.nekohasekai.sagernet.planb

import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import libcore.Libcore

/**
 * VK-TURN (vkturn) Plan-B transport. Wraps the existing libcore `StartVkturn(...)` →
 * `VkturnTunnel.LocalEndpoint()/Stop()` surface. Unlike olcrtc, the vkturn tunnel is a
 * STABLE-endpoint transport (B / Option 2, fixed-addr restart): `LocalEndpoint()` never
 * changes across an internal relay re-bootstrap, so [start] AddPeers the quic URL ONCE.
 * Internal relay deaths (~every 14min) briefly flap the quic peer down→up behind the
 * same port; the [PlanBCoordinator] tolerates that flap (see VK_FLAP_GRACE) and does
 * NOT tear the tunnel down — the tunnel self-heals.
 *
 * vkturn is the SECONDARY Plan-B leg (hot standby) → ygg peer priority
 * [VKTURN_PEER_PRIORITY] = 20 (olcrtc, primary, is 10).
 *
 * State() / SetVkturnLastResort / ResetVkturnCaptchaLockout are reached via [VkturnApi]
 * (reflection-optional) so this compiles against the current aar and lights up when the
 * vkturn-B aar lands.
 */
class VkturnTransport(
    private val scope: CoroutineScope,
    private val peer: String,
    private val hashes: String,
    private val password: String,
    private val workers: Int,
    private val hashGroup: String = "",
    private val hashToken: String = "",
) : PlanBTransport {

    companion object {
        private const val TAG = "VkturnTransport"
        private const val POLL_MS = 3_000L

        // Defaults the legacy in-process path baked in (yggdrasil.go SetVkturnFailback).
        private const val DEVICE_ID = "sb-ygg"
        private const val CAPTCHA_MODE = "auto"
        private const val FINGERPRINT = "chrome"

        // ygg peer priority for the vkturn tunnel — SECONDARY (olcrtc primary is 10).
        private const val VKTURN_PEER_PRIORITY = 20
    }

    override val name get() = "vk"

    @Volatile
    override var state: TunnelState = TunnelState.OFF
        private set

    @Volatile
    private var job: Job? = null

    @Volatile
    private var tunnel: libcore.VkturnTunnel? = null

    @Volatile
    private var addedPeer: String? = null

    @Volatile
    private var lastOnPeerDown: ((String) -> Unit)? = null

    override val running get() = job?.isActive == true

    override fun start(onPeerUp: (String) -> Unit, onPeerDown: (String) -> Unit) {
        if (running) return
        lastOnPeerDown = onPeerDown
        state = TunnelState.BOOTSTRAPPING

        job = scope.launch {
            // StartVkturn returns fast (binds the local socket before return); the quic
            // peer comes up a bit later when the first relay establishes. So we can
            // AddPeer immediately on return — ygg brings the peer Up when ready.
            val t = try {
                withContext(Dispatchers.IO) {
                    Libcore.startVkturn(
                        peer, hashes, password, workers.toLong(),
                        DEVICE_ID, CAPTCHA_MODE, FINGERPRINT,
                        "",  // clientIDs (default)
                        "",  // listenAddr (vkturn picks a port; LocalEndpoint() returns it)
                        hashGroup, hashToken,
                    )
                }
            } catch (e: Throwable) {
                Logs.d("$TAG: StartVkturn failed: ${e.message}")
                state = TunnelState.DOWN
                return@launch
            }
            tunnel = t
            val endpoint = try {
                t.localEndpoint()
            } catch (e: Throwable) {
                Logs.d("$TAG: localEndpoint failed: ${e.message}")
                state = TunnelState.DOWN
                return@launch
            }
            val url = "quic://$endpoint?priority=$VKTURN_PEER_PRIORITY"
            addedPeer = url
            state = TunnelState.CARRYING
            onPeerUp(url)
            Logs.d("$TAG: vkturn ygg peer up $url")

            // Monitor State() for the indicator + the coordinator's backoff. Pre-B aar
            // (no State()) → stay CARRYING (the tunnel started; the flap/flagged signal
            // simply isn't available yet).
            while (isActive) {
                state = when (VkturnApi.tunnelState(tunnel)) {
                    "carrying" -> TunnelState.CARRYING
                    "bootstrapping" -> TunnelState.BOOTSTRAPPING
                    "flagged" -> TunnelState.FLAGGED
                    "down" -> TunnelState.DOWN
                    else -> TunnelState.CARRYING  // State() absent (pre-B) → assume up
                }
                delay(POLL_MS)
            }
        }
    }

    override fun stop() {
        job?.cancel()
        job = null
        val p = addedPeer
        addedPeer = null
        if (p != null) lastOnPeerDown?.let { try { it(p) } catch (_: Throwable) {} }
        try {
            tunnel?.stop()
        } catch (e: Throwable) {
            Logs.d("$TAG: tunnel.stop failed: ${e.message}")
        }
        tunnel = null
        state = TunnelState.OFF
    }
}
