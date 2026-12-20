package io.nekohasekai.sagernet.planb

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.BatteryManager
import android.os.Build
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import libcore.YggdrasilInstance
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/** Indicator snapshot polled by the UI (🅱️ W/V/Y letters). */
data class PlanBStatus(
    val active: Boolean = false,        // Plan B engaged (any tunnel running)
    val wb: TunnelState = TunnelState.OFF,
    val vk: TunnelState = TunnelState.OFF,
)

/**
 * Unified Plan-B coordinator. Replaces the two independent controllers (the Go
 * in-process manageVkturnFailback + the standalone Kotlin OlcrtcFailback) with ONE
 * Kotlin loop that drives both tunnels as Yggdrasil peers:
 *  - olcrtc (WB-streams) — PRIMARY (peer priority 10),
 *  - vkturn (VK-TURN)    — SECONDARY / hot standby (priority 20).
 *
 * The coordinator owns the Plan-B decision (when to engage/tear down), AddPeer/RemovePeer
 * for both tunnels, staggering, promotion, battery awareness, the recovery gate (a real
 * peer up only opens a retest — teardown needs the probe to survive WITHOUT our tunnels
 * in ygg's peer list), the last-resort signal that gates vkturn's human captcha, and the
 * per-tunnel state for the indicator. Each transport handles HOW to keep itself up; the
 * coordinator decides WHEN.
 *
 * Both tunnels peered at once → ygg auto-fails-over instantly (no re-bootstrap gap).
 */
class PlanBCoordinator(
    private val scope: CoroutineScope,
    private val ygg: YggdrasilInstance,
    private val olcrtc: PlanBTransport?,    // null when WB-streams (olcrtc) isn't enabled
    private val vkturn: PlanBTransport?,   // null when vkturn isn't configured
    private val nowProvider: () -> Long = System::currentTimeMillis,
) {

    companion object {
        private const val TAG = "PlanBCoordinator"
        private const val POLL_MS = 3_000L

        // Consecutive probeStatus==0 reads before engaging Plan B — confirm a sustained
        // outage (~15s) rather than failing over on a transient ygg blip.
        private const val DOWN_STREAK_TO_ACTIVATE = 5

        // Consecutive ticks with a real peer up before OPENING a recovery retest (the
        // retest, not this streak, decides teardown). A real overlay peer (regular or
        // yandex) can flicker Up for a tick or two during a block transition, and a retest
        // briefly withdraws the tunnels, so don't start one on a single flicker. ~3 ticks
        // (~9s) — symmetric with DOWN_STREAK_TO_ACTIVATE.
        private const val RECOVERY_CONFIRM_TICKS = 3

        // Let the primary (olcrtc) settle before bringing up the secondary, so two
        // anti-bot bootstraps (WB auth + VK captcha) don't fire at once.
        private const val STAGGER_DELAY_MS = 15_000L

        // If olcrtc can't reach CARRYING within this, promote vkturn NOW (don't wait for
        // the stagger) — the primary is failing to establish (e.g. no rooms).
        private const val PROMOTE_T1_MS = 30_000L

        // vkturn's quic peer flaps down→up (~1s) on each internal relay re-bootstrap
        // (~every 14min). Ignore a vkturn DOWN shorter than this; only a sustained down
        // is a real failure (Option 2 / fixed-addr restart, agreed with vkturn 2026-06-11).
        private const val VK_FLAP_GRACE_MS = 90_000L

        // After vkturn reports flagged (IP banned), back off restarting it for a while
        // (battery/data + less reputation heat). Cleared on a network change.
        private const val VK_FLAGGED_BACKOFF_MS = 5 * 60_000L

        // Skip the secondary below this battery level unless charging (resource-aware).
        private const val LOW_BATTERY_PCT = 20

        // ── Recovery retest ──
        // A real peer being link-up does NOT mean we're online: Plan B only engages on
        // probe==0, so by construction every peer up at that moment is one that gives no
        // path out. The only honest test is to take our tunnels out of ygg's peer list and
        // watch the probe — but the helpers stay alive, so restoring is a ~2s re-dial
        // rather than a full re-bootstrap.
        //
        // Window: the probe polls every 10s while reachable (probeIntervalSlow) with a 5s
        // dial timeout, so a loss needs up to ~15s to show. 30s covers that with margin.
        private const val RETEST_WINDOW_MS = 30_000L

        // Ignore the probe right after suspending: ygg has to re-route and the probe's
        // cached verdict is up to one interval stale, so an early 0 says nothing.
        private const val RETEST_GRACE_MS = 8_000L

        // A peer that failed the retest keeps being link-up, so without a backoff it would
        // re-trigger a retest every few ticks and keep dropping the carry.
        private const val RETEST_BACKOFF_MS = 10 * 60_000L
    }

    @Volatile
    var status: PlanBStatus = PlanBStatus()
        private set

    private var job: Job? = null

    // url -> host (host:port) for every tunnel peer the transports have handed us. The
    // recovery gate excludes these hosts. Concurrent: callbacks fire off transport threads.
    private val peerHosts = ConcurrentHashMap<String, String>()

    // While a recovery retest runs the tunnel peers are withdrawn from ygg but stay
    // tracked here, so a peer a transport brings up mid-retest is recorded and only
    // handed to ygg on resume. Guarded by peerLock together with the ygg calls, so a
    // transport callback can't slip an AddPeer past a suspend.
    private val peerLock = Any()

    @Volatile
    private var peersSuspended = false

    @Volatile
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    private fun onPeerUp(url: String) {
        val host = try { URI(url).let { "${it.host}:${it.port}" } } catch (_: Throwable) { "" }
        synchronized(peerLock) {
            if (host.isNotBlank()) peerHosts[url] = host
            if (peersSuspended) {
                Logs.d("$TAG: peer $url recorded (retest in progress, not added)")
                return
            }
            try {
                ygg.addPeerURL(url)
                Logs.d("$TAG: AddPeer $url")
            } catch (e: Throwable) {
                Logs.d("$TAG: AddPeer failed for $url: ${e.message}")
                peerHosts.remove(url)
            }
        }
    }

    private fun onPeerDown(url: String) {
        synchronized(peerLock) {
            peerHosts.remove(url)
            if (peersSuspended) return  // not in ygg's list right now
            try {
                ygg.removePeerURL(url)
                Logs.d("$TAG: RemovePeer $url")
            } catch (e: Throwable) {
                Logs.d("$TAG: RemovePeer failed for $url: ${e.message}")
            }
        }
    }

    /** Withdraw every tunnel peer from ygg, keeping the helpers (and our bookkeeping)
     * alive so [resumeTunnelPeers] is a re-dial, not a re-bootstrap. */
    private fun suspendTunnelPeers() {
        synchronized(peerLock) {
            if (peersSuspended) return
            peersSuspended = true
            peerHosts.keys.forEach { url ->
                try { ygg.removePeerURL(url) } catch (e: Throwable) {
                    Logs.d("$TAG: retest suspend failed for $url: ${e.message}")
                }
            }
            Logs.d("$TAG: retest: withdrew ${peerHosts.size} tunnel peer(s) from ygg")
        }
    }

    private fun resumeTunnelPeers() {
        synchronized(peerLock) {
            if (!peersSuspended) return
            peersSuspended = false
            peerHosts.keys.forEach { url ->
                try { ygg.addPeerURL(url) } catch (e: Throwable) {
                    Logs.d("$TAG: retest resume failed for $url: ${e.message}")
                }
            }
            Logs.d("$TAG: retest: restored ${peerHosts.size} tunnel peer(s)")
        }
    }

    private fun excludeHosts(): String = peerHosts.values.joinToString(",")

    /**
     * Peers that might mean "we're online without the tunnels", from ygg's "host(uri),…"
     * list of up peers minus our own. Candidates only — the retest decides.
     *
     * Deliberately NOT filtered by kind. A link-local `fe80::…%iface` peer is a LAN
     * neighbour found over multicast, and it is tempting to dismiss it as "not an uplink"
     * — but on-device it demonstrably relayed a working path (2026-08-06: `probe [ru]:
     * primary back` through a multicast neighbour, before any tunnel was up). Whether a
     * peer carries is not knowable from its address, so every peer gets the same test.
     */
    private fun recoveryCandidates(): List<String> {
        val raw = try { ygg.upPeersExcept(excludeHosts()) } catch (_: Throwable) { "" }
        if (raw.isBlank()) return emptyList()
        return raw.split(",").mapNotNull { entry ->
            entry.substringBefore("(").trim().ifEmpty { null }
        }
    }

    fun start() {
        stop()
        registerNetworkCallback()
        job = scope.launch {
            var downStreak = 0
            var realUpStreak = 0
            var olcrtcStartedAt = 0L
            var vkturnDownSince = 0L
            var vkturnFlaggedUntil = 0L
            var retestStartedAt = 0L
            var retestBackoffUntil = 0L

            while (isActive) {
                val now = nowProvider()
                val anyRunning = (olcrtc?.running == true) || (vkturn?.running == true)

                // Recovery: a REAL overlay peer returned (a normal peer, a yandex failback
                // peer or a LAN neighbour), excluding our own tunnel hosts. Only
                // evaluated WHILE Plan B is up, and the streak is reset whenever Plan B is
                // down — so a real peer that was link-up (but NOT carrying, since probe==0)
                // during the pre-engage outage window cannot pre-load the streak and tear a
                // freshly-started Plan B down on its first tick. Debounced
                // (RECOVERY_CONFIRM_TICKS) against a brief post-engage flicker.
                //
                // Link-up alone is NOT proof of recovery — it is the peer's socket, not a
                // path out. So a confirmed streak only opens a retest: the tunnels leave
                // ygg's peer list (helpers stay alive) and the probe decides. Plan B is torn
                // down only if the probe holds up WITHOUT the tunnels carrying it.
                if (anyRunning) {
                    val candidates = recoveryCandidates()
                    val realUp = candidates.isNotEmpty()
                    realUpStreak = if (realUp) realUpStreak + 1 else 0
                    // Only while the streak is building toward a retest. Past that the
                    // peer just sits there up (backoff after a failed retest), and logging
                    // it every tick buries everything else.
                    if (realUp && retestStartedAt == 0L && realUpStreak <= RECOVERY_CONFIRM_TICKS) {
                        Logs.d("$TAG: realUp streak=$realUpStreak excl=[${excludeHosts()}] candidates=$candidates")
                    }

                    if (retestStartedAt != 0L) {
                        val probe = try { ygg.probeStatus } catch (_: Throwable) { -1L }
                        val elapsed = now - retestStartedAt
                        when {
                            // The candidate vanished mid-retest → nothing left to confirm.
                            !realUp -> {
                                Logs.d("$TAG: retest aborted (candidate peer gone) → tunnels back")
                                resumeTunnelPeers()
                                retestStartedAt = 0L
                            }
                            // Probe died without the tunnels → the peer carries nothing.
                            elapsed >= RETEST_GRACE_MS && probe == 0L -> {
                                Logs.d("$TAG: retest FAILED after ${elapsed}ms (probe==0 without tunnels) → tunnels back, backoff ${RETEST_BACKOFF_MS}ms")
                                resumeTunnelPeers()
                                retestStartedAt = 0L
                                retestBackoffUntil = now + RETEST_BACKOFF_MS
                                realUpStreak = 0
                            }
                            // Probe held for the full window with our peers withdrawn.
                            elapsed >= RETEST_WINDOW_MS -> {
                                Logs.d("$TAG: retest PASSED (probe=$probe without tunnels) → tear down Plan B")
                                olcrtc?.stop()
                                vkturn?.stop()
                                synchronized(peerLock) {
                                    peerHosts.clear()
                                    peersSuspended = false
                                }
                                retestStartedAt = 0L
                                downStreak = 0
                                realUpStreak = 0
                                olcrtcStartedAt = 0L
                                vkturnDownSince = 0L
                                VkturnApi.setLastResort(false)
                                publishStatus(false)
                                delay(POLL_MS)
                                continue
                            }
                        }
                        // Plan B is still up (helpers alive) even while its peers are
                        // withdrawn — keep the indicator honest.
                        publishStatus(true)
                        delay(POLL_MS)
                        continue
                    }

                    if (realUpStreak >= RECOVERY_CONFIRM_TICKS) {
                        if (now >= retestBackoffUntil) {
                            Logs.d("$TAG: real peer up (×$realUpStreak) $candidates → retest: withdrawing tunnels for up to ${RETEST_WINDOW_MS}ms")
                            suspendTunnelPeers()
                            retestStartedAt = now
                            delay(POLL_MS)
                            continue
                        } else if (realUpStreak == RECOVERY_CONFIRM_TICKS) {
                            // Say it once, so a Plan B that keeps holding next to an up
                            // peer is explainable in the log rather than looking stuck.
                            Logs.d("$TAG: real peer up $candidates but it failed a retest — holding Plan B for another ${(retestBackoffUntil - now) / 1000}s")
                        }
                    }
                } else {
                    realUpStreak = 0
                    if (retestStartedAt != 0L) {
                        // Transports died under us mid-retest; don't leave peers withdrawn.
                        resumeTunnelPeers()
                        retestStartedAt = 0L
                    }
                }

                // Not yet engaged → arm Plan B only after a sustained probe outage.
                if (!anyRunning) {
                    val probe = try { ygg.probeStatus } catch (_: Throwable) { -1L }
                    downStreak = if (probe == 0L) downStreak + 1 else 0
                    if (downStreak < DOWN_STREAK_TO_ACTIVATE) {
                        VkturnApi.setLastResort(false)
                        publishStatus(false)
                        delay(POLL_MS)
                        continue
                    }
                    Logs.d("$TAG: Plan B engaged (probe==0 ×$downStreak)")
                }

                // ── Plan B holds ──
                // Primary first (if WB-streams is enabled; null = vkturn-only profile).
                if (olcrtc != null && !olcrtc.running) {
                    olcrtc.start(::onPeerUp, ::onPeerDown)
                    olcrtcStartedAt = now
                }

                val olcrtcCarrying = olcrtc?.state == TunnelState.CARRYING
                val olcrtcUptime = now - olcrtcStartedAt

                // Secondary (vkturn): stagger after the primary settles, OR promote NOW
                // if the primary can't establish within T1. Battery-aware; backs off
                // after a flag.
                if (vkturn != null) {
                    val backedOff = now < vkturnFlaggedUntil
                    val promote = olcrtc != null && olcrtc.running && !olcrtcCarrying && olcrtcUptime >= PROMOTE_T1_MS
                    // No primary to stagger behind on a vkturn-only profile → bring vkturn up at once.
                    val staggerReady = olcrtc == null || (olcrtc.running && olcrtcUptime >= STAGGER_DELAY_MS)
                    if (!vkturn.running && !backedOff && (promote || (staggerReady && batteryOK()))) {
                        Logs.d("$TAG: bring up vkturn (promote=$promote stagger=$staggerReady)")
                        vkturn.start(::onPeerUp, ::onPeerDown)
                    }
                    // Flap / flagged handling on the running secondary.
                    //
                    // STANDBY IDLE: while olcrtc CARRIES, a vkturn DOWN/FLAGGED is not a
                    // failure — the Go side slow-cycles a gentle auto-solver probe
                    // (~5min jittered, setStandbyLockout) and keeps the stable endpoint
                    // bound. Stopping it here would kill that socket and turn every
                    // standby pause into a stop/start churn (worst with the sticky
                    // flagged verdict: State()=="flagged" for hours → restart loop).
                    // Leave the tunnel alone; promotion (SetLastResort(true) below, on
                    // the next tick after olcrtc stops carrying) clears the probe pause
                    // Go-side and vkturn retries immediately. vkturnDownSince stays 0 in
                    // this window so the grace timer starts FRESH on promotion — the
                    // instant retry gets its full VK_FLAP_GRACE_MS to establish.
                    if (vkturn.running) {
                        when (vkturn.state) {
                            TunnelState.FLAGGED -> {
                                if (olcrtcCarrying) {
                                    vkturnDownSince = 0L  // standby idle, Go slow-cycles
                                } else {
                                    Logs.d("$TAG: vkturn flagged → back off ${VK_FLAGGED_BACKOFF_MS}ms")
                                    vkturnFlaggedUntil = now + VK_FLAGGED_BACKOFF_MS
                                    vkturn.stop()
                                    vkturnDownSince = 0L
                                }
                            }
                            TunnelState.DOWN -> {
                                if (olcrtcCarrying) {
                                    vkturnDownSince = 0L  // standby idle, Go slow-cycles
                                } else if (vkturnDownSince == 0L) {
                                    // Tolerate a short relay-re-bootstrap flap; only a
                                    // sustained down is a real failure.
                                    vkturnDownSince = now
                                } else if (now - vkturnDownSince > VK_FLAP_GRACE_MS) {
                                    Logs.d("$TAG: vkturn down > grace → stop (will retry)")
                                    vkturn.stop()
                                    vkturnDownSince = 0L
                                }
                            }
                            else -> vkturnDownSince = 0L
                        }
                    }
                }

                // Last resort iff vkturn is the only way online: olcrtc isn't carrying
                // (a carrying yandex peer would have tripped recovery above, so if we're
                // here yandex isn't carrying either). Gates vkturn's human captcha.
                VkturnApi.setLastResort(!olcrtcCarrying)
                publishStatus(true)

                delay(POLL_MS)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        // Cancelling the loop can leave a retest half-done; put the peers back so the
        // teardown below removes them from ygg for real.
        resumeTunnelPeers()
        olcrtc?.stop()
        vkturn?.stop()
        // Drop any peers still tracked (defensive: transports report down on stop, but
        // make sure nothing leaks into ygg's peer list).
        peerHosts.keys.toList().forEach { onPeerDown(it) }
        unregisterNetworkCallback()
        VkturnApi.setLastResort(false)
        publishStatus(false)
    }

    /** Network changed (new egress IP candidate) → clear the VK captcha lockout so a
     * retry can happen without an app restart, and lift any flagged backoff. */
    private fun onNetworkChanged() {
        // Reset the captcha BACKOFF only (fast auto-solver retry on the new IP), but KEEP
        // the sticky flagged-egress verdict — else a flapping network / operator switch
        // re-arms the futile human captcha (the flag clears only on a real creds success).
        Logs.d("$TAG: network changed → reset vkturn captcha backoff (keep flagged verdict)")
        VkturnApi.resetCaptchaBackoff()
    }

    private fun publishStatus(active: Boolean) {
        status = PlanBStatus(
            active = active,
            wb = olcrtc?.state ?: TunnelState.OFF,
            vk = vkturn?.state ?: TunnelState.OFF,
        )
    }

    private fun batteryOK(): Boolean {
        return try {
            val bm = SagerNet.application.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val charging = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && bm.isCharging
            charging || pct < 0 || pct >= LOW_BATTERY_PCT
        } catch (_: Throwable) {
            true  // unknown → don't block the secondary
        }
    }

    private fun registerNetworkCallback() {
        // registerDefaultNetworkCallback is API 24+. On older devices the auto
        // captcha-lockout reset on network change is simply unavailable (nice-to-have).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        try {
            val cm = SagerNet.application.getSystemService(Context.CONNECTIVITY_SERVICE)
                as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    onNetworkChanged()
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            netCallback = cb
        } catch (e: Throwable) {
            Logs.d("$TAG: registerDefaultNetworkCallback failed: ${e.message}")
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = netCallback ?: return
        netCallback = null
        try {
            val cm = SagerNet.application.getSystemService(Context.CONNECTIVITY_SERVICE)
                as ConnectivityManager
            cm.unregisterNetworkCallback(cb)
        } catch (_: Throwable) {
        }
    }
}
