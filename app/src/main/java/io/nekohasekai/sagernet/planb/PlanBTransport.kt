package io.nekohasekai.sagernet.planb

/**
 * State of a single Plan-B tunnel, surfaced to the 🅱️ W/V/Y indicator and read by
 * the coordinator for backoff/promotion decisions.
 *
 * Indicator colour mapping (per the 2026-06-11 master spec):
 *  - CARRYING      → GREEN  (tunnel up, its ygg peer is carrying)
 *  - BOOTSTRAPPING → YELLOW (joining a room / solving captcha / WRAP handshake)
 *  - DOWN          → YELLOW while the transport is still running (retrying); the
 *                    coordinator only treats a *sustained* DOWN as a real failure
 *  - FLAGGED       → RED    (IP-banned / gave up — vkturn only)
 *  - OFF           → no letter (transport not started)
 */
enum class TunnelState { OFF, BOOTSTRAPPING, CARRYING, FLAGGED, DOWN }

/**
 * A Plan-B failback transport that, once started, keeps itself up and exposes its
 * tunnel as an Yggdrasil peer. Both olcrtc (WB-streams) and vkturn (VK-TURN) are
 * transports; the [PlanBCoordinator] decides WHEN each should run, while each
 * transport handles HOW to keep itself up (room rotation, relay re-bootstrap, …).
 *
 * Peering is owned by the COORDINATOR: a transport reports a peer becoming usable
 * via [onPeerUp] (a ygg peer URL incl. `?priority=`) and going away via [onPeerDown].
 * A stable-endpoint transport (vkturn) fires [onPeerUp] once; a rotating one (olcrtc)
 * may fire repeatedly, each new URL preceded by an [onPeerDown] of the old one.
 *
 * Implementations must be non-blocking: [start] kicks off bring-up in its own
 * coroutine so the coordinator's poll loop stays responsive.
 */
interface PlanBTransport {
    /** Short tag for the indicator letter: "wb" | "vk". */
    val name: String

    /** Live tunnel state (volatile-backed; safe to read off the bring-up thread). */
    val state: TunnelState

    /** True between [start] and [stop] — authoritative for "should this be up". */
    val running: Boolean

    /**
     * Bring the tunnel up (idempotent; no-op if already running). Non-blocking.
     * @param onPeerUp   invoked with a ygg peer URL the coordinator should AddPeer.
     * @param onPeerDown invoked with a previously-up URL to RemovePeer (rotation/death).
     */
    fun start(onPeerUp: (String) -> Unit, onPeerDown: (String) -> Unit)

    /** Tear the tunnel down and release resources. Idempotent. */
    fun stop()
}
