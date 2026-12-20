package io.nekohasekai.sagernet.planb

import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.LOCALHOST
import io.nekohasekai.sagernet.fmt.OLCRTC_PEER_PORT_B
import io.nekohasekai.sagernet.fmt.OLCRTC_SOCKS_PORT
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.olcrtc.OlcrtcFeed
import io.nekohasekai.sagernet.olcrtc.OlcrtcManager
import io.nekohasekai.sagernet.olcrtc.OlcrtcRoom
import io.nekohasekai.sagernet.olcrtc.parseOlcrtcRooms
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import libcore.Libcore
import moe.matsuri.nb4a.utils.Util
import org.json.JSONObject
import java.net.URLEncoder

/**
 * WB-streams (olcrtc) Plan-B transport. Once [start]ed it keeps an olcrtc carrier-room
 * helper up as an Yggdrasil tcp peer, rotating rooms when one dies and refreshing the
 * room pool off the OLC1 VK wall when the cached pool runs dry under a block.
 *
 * This absorbs the olcrtc bring-up + rotation + wall-refresh logic that used to live in
 * the standalone OlcrtcFailback poller. The Plan-B *decision* (when to run, when to tear
 * down on recovery) now lives in [PlanBCoordinator]; this transport only keeps olcrtc up
 * while running, and reports its ygg peer up/down via callbacks so the coordinator owns
 * AddPeer/RemovePeer.
 *
 * olcrtc is the PRIMARY Plan-B leg → ygg peer priority [OLCRTC_PEER_PRIORITY] = 10.
 */
class OlcrtcTransport(
    private val scope: CoroutineScope,
    private val roomsJson: String,
    private val wallGroup: String = "",
    private val wallToken: String = "",
    private val feedKey: String = "",
    // Reports the cumulative rx bytes of the olcrtc ygg peer at host:port, or a negative
    // value when that peer is down. We treat "carrying" as rx > 0, NOT merely link-up:
    // a zombie helper (dead WB room) still accepts the node's re-dial and holds it a few
    // seconds, so the ygg link reads Up with rx=0 the whole time. With the capped 5s link
    // backoff re-dialing constantly, an Up-only check saw a fresh "up" blip more often
    // than the dead-peer grace and never reaped the zombie (rooms never rotated, wall
    // never refreshed → Plan B peered-but-dead). A real link accrues rx within ~1s, so
    // rx>0 is the true carry signal. Backed by Libcore.PeerRxBytes.
    private val peerRx: (String) -> Long = { -1 },
    // True while the end-to-end exit probe reads reachable. Used only to excuse a FROZEN
    // rx counter: with the exit green there is no emergency and an idle-but-healthy link
    // must not get its scarce room reaped; with the exit red, probe attempts flow through
    // the tunnel every few seconds, so a healthy carrier cannot stay frozen.
    private val probeOk: () -> Boolean = { false },
    private val nowProvider: () -> Long = System::currentTimeMillis,
) : PlanBTransport {

    companion object {
        private const val TAG = "OlcrtcTransport"
        private const val POLL_MS = 3_000L

        // Don't re-attempt activation faster than this after a start/exit — spaces out
        // room-burning when a holder isn't answering. A real carrier room is a scarce,
        // TTL-bound resource.
        private const val ATTEMPT_COOLDOWN_MS = 20_000L

        // RU-whitelisted resolver reachable under a block; the helper has no
        // /etc/resolv.conf so it needs one passed explicitly (see ACTIVATION.md).
        private const val PLAN_B_DNS = "77.88.8.8:53"

        // Don't hit the VK wall faster than this when refreshing the room pool under a
        // block — wall.get is a rate-limited VK API call. Only fires when the cached
        // pool is exhausted.
        private const val WALL_FETCH_PERIOD_MS = 60_000L

        // ygg peer priority for the olcrtc tunnel. olcrtc is the PRIMARY Plan-B leg
        // (lower = preferred in ygg); vkturn is the secondary at 20.
        private const val OLCRTC_PEER_PRIORITY = 10

        // Priority for the always-hot bridge peer (second helper on OLCRTC_PEER_PORT_B).
        // One worse than the primary so ygg keeps routing over the primary while it's
        // alive, but still better than vkturn (20) — the bridge is a hot standby olcrtc
        // route that ygg flips to the instant the primary's link drops, with no
        // re-bootstrap gap.
        private const val OLCRTC_BRIDGE_PRIORITY = 11

        // Don't re-attempt a bridge bring-up faster than this (a failed warm is
        // best-effort; we just degrade to single-peer carry and retry later). Kept short
        // relative to the ~60s room life so a consumed bridge is re-warmed promptly on a
        // churny link, but long enough not to burn the room pool on a start-fail loop.
        private const val BRIDGE_ATTEMPT_COOLDOWN_MS = 10_000L

        // The helper process can stay alive (listening, accept+EOF) after its carrier
        // room dies → the ygg peer is down but isActive() is true. If the ygg peer stays
        // down this long while the process lingers, treat the helper as a zombie: kill it
        // and rotate. Kept comfortably above the normal post-AddPeer connect (~2s) but
        // tightened from 20s → 8s: on a lossy/blocked link the carrier zombies mid-session
        // and 20s of dead carry was a big chunk of the felt drop, so reap + rotate faster.
        private const val PEER_DEAD_GRACE_MS = 8_000L

        // How long a non-zero rx counter may sit unchanged before a peer stops counting
        // as carrying (see peerCarrying). Comfortably above the ~10s slow probe interval
        // so probe-driven traffic always refreshes a healthy carrier in time.
        private const val RX_FROZEN_MS = 15_000L

        // A room whose helper never comes up (no READY → start() returns null) is dead for
        // a reason the client can't see: e.g. a room-farm leader failover released
        // it and carrier-auth now 403s ("guests cannot create rooms"). Such a room never
        // zombies (the PEER_DEAD path needs a live process) and its TTL hasn't passed, so
        // without blacklisting it nextLiveRoom keeps returning it → the pool never goes dry
        // → the wall-refresh branch (gated on live == null) never fires → stuck on the dead
        // leader's rooms until they time-expire (~45m). Blacklist after this many CONSECUTIVE
        // start-failures (1 retry absorbs a one-off transient before we drop a maybe-good room).
        private const val START_FAIL_RETRIES = 1
    }

    override val name get() = "wb"

    @Volatile
    override var state: TunnelState = TunnelState.OFF
        private set

    @Volatile
    private var job: Job? = null

    // The olcrtc peer URL currently reported up (so we can report it down on death /
    // rotation / stop). @Volatile: the onExit callback fires on the helper's wait
    // thread, off the poll coroutine.
    @Volatile
    private var addedPeer: String? = null

    // The bridge peer URL currently AddPeer'd (a second helper on OLCRTC_PEER_PORT_B
    // kept hot on another room), or null when no bridge is up. @Volatile: stop() reads
    // it off the caller thread.
    @Volatile
    private var bridgePeer: String? = null

    override val running get() = job?.isActive == true

    override fun start(onPeerUp: (String) -> Unit, onPeerDown: (String) -> Unit) {
        if (running) return
        lastOnPeerDown = onPeerDown
        val localAddr = "$LOCALHOST:$OLCRTC_SOCKS_PORT"
        val bridgeAddr = "$LOCALHOST:$OLCRTC_PEER_PORT_B"
        if (parseOlcrtcRooms(roomsJson).isEmpty()) {
            Logs.d("$TAG: started with no cached rooms — will refresh from the OLC1 wall under Plan B")
        }
        state = TunnelState.BOOTSTRAPPING

        job = scope.launch {
            // Mutable: the /sub snapshot is only the seed. Under a block /sub is
            // unreachable (ygg-only), so when the cached pool runs dry we refresh it
            // from the OLC1 VK wall — the one fresh-room channel that survives a block.
            var rooms = parseOlcrtcRooms(roomsJson)
            var roomIdx = 0
            var lastAttemptMs = 0L
            var lastWallFetchMs = 0L
            var peerDeadSince = 0L
            // Rooms whose helper came up but never carried (zombie: holder heartbeats but
            // a client can't complete WebRTC signaling). Skipped by nextLiveRoom so we
            // don't loop on a bad-but-unexpired room; cleared when a wall refresh brings a
            // fresh pool. Mutated only on this (loop) coroutine.
            val badRooms = HashSet<String>()
            // Consecutive start-failures per room (helper never reached READY). A room is
            // promoted into badRooms once this exceeds START_FAIL_RETRIES — that's how a
            // farm failover (dead-but-unexpired rooms that fail to START, not zombie) lets
            // the pool go dry → wall refresh → the new leader's rooms. Reset when a room
            // carries or a fresh pool arrives.
            val startFails = HashMap<String, Int>()
            var currentRoomId: String? = null

            // Always-hot bridge bookkeeping (see the bridge block below).
            var lastBridgeAttemptMs = 0L
            var bridgeRoomId: String? = null
            var bridgePeerDeadSince = 0L

            // Helper died (room expired / holder dropped). Fires from the helper's wait
            // thread → the next eligible tick rotates to the next room.
            val onExit: (String) -> Unit = { reason ->
                // Stable endpoint: the primary helper restarts on the SAME local addr, so
                // we KEEP the ygg peer (don't onPeerDown). ygg holds the peer configured
                // and re-dials when the next room's helper comes up — no AddPeer/RemovePeer
                // churn on the primary. The bridge (below) covers the carry gap while the
                // primary rebuilds, so this death is no longer felt by the user.
                state = TunnelState.DOWN
                Logs.d("$TAG: primary helper exited ($reason) → next tick rotates (ygg peer kept)")
            }
            // Bridge helper died on its own (its room hit ~60s). Log only — the loop's
            // bridge block RemovePeers the dead bridge port on the next tick.
            val bridgeOnExit: (String) -> Unit = { reason ->
                Logs.d("$TAG: bridge helper exited ($reason) → next tick retires the bridge peer")
            }
            // Retire the bridge: RemovePeer its URL and kill the helper (graceful so the
            // holder frees the room's peer slot fast). The PRIMARY peer (addedPeer, 11080)
            // is untouched, so olcrtc is never fully absent from the coordinator's recovery
            // exclude-set → removing the bridge can't trip a false recovery.
            val retireBridge: (String) -> Unit = { reason ->
                val bp = bridgePeer
                bridgePeer = null
                bridgeRoomId = null
                bridgePeerDeadSince = 0L
                if (bp != null) try { onPeerDown(bp) } catch (_: Throwable) {}
                OlcrtcManager.stop(bridgeAddr, graceful = true)
                Logs.d("$TAG: bridge retired ($reason)")
            }

            while (isActive) {
                val now = nowProvider()
                val primaryActive = OlcrtcManager.isActive(localAddr)
                val primaryHost = addedPeer?.substringAfter("://")?.substringBefore("?")
                var primaryCarrying = false

                if (primaryActive) {
                    // Process is alive, but verify the ygg peer is ACTUALLY carrying
                    // (rx > 0) — the helper can linger (accept, then rx-silent) after its
                    // carrier room dies, showing link-up with no traffic.
                    if (primaryHost == null || peerCarrying(primaryHost)) {
                        primaryCarrying = true
                        state = TunnelState.CARRYING
                        peerDeadSince = 0L
                    } else {
                        // Helper alive but ygg peer down → likely a dead carrier.
                        if (peerDeadSince == 0L) peerDeadSince = now
                        if (now - peerDeadSince > PEER_DEAD_GRACE_MS) {
                            // Blacklist this room so we rotate AWAY from it (and force a
                            // wall refresh once nothing else is live) instead of looping
                            // on the same zombie every ~30s.
                            currentRoomId?.let { badRooms.add(it) }
                            Logs.d("$TAG: helper alive but ygg peer not carrying (rx≤0) >${PEER_DEAD_GRACE_MS}ms → blacklist room $currentRoomId, kill zombie + rotate")
                            OlcrtcManager.stop(localAddr)        // → onExit fires
                            state = TunnelState.DOWN
                            peerDeadSince = 0L
                        } else {
                            state = TunnelState.BOOTSTRAPPING
                        }
                    }
                } else {
                    peerDeadSince = 0L
                    // Helper not up → (re)attempt with cooldown.
                    if (now - lastAttemptMs < ATTEMPT_COOLDOWN_MS) {
                        if (state == TunnelState.CARRYING) state = TunnelState.DOWN
                    } else {
                        lastAttemptMs = now
                        state = TunnelState.BOOTSTRAPPING

                        var live = nextLiveRoom(rooms, roomIdx, now, badRooms)
                        // Cached pool exhausted: /sub is unreachable, so pull a fresh room
                        // set off the OLC1 VK wall (rate-limited).
                        if (live == null) {
                            val cooldownOK = now - lastWallFetchMs >= WALL_FETCH_PERIOD_MS
                            Logs.d("$TAG: pool dry → wall-refresh gate: feedKey=${feedKey.isNotBlank()} group=${wallGroup.isNotBlank()} token=${wallToken.isNotBlank()} cooldownOK=$cooldownOK")
                            if (feedKey.isNotBlank() && wallGroup.isNotBlank() && cooldownOK) {
                                lastWallFetchMs = now
                                val fresh = fetchWallRooms(wallGroup, wallToken, feedKey)
                                Logs.d("$TAG: OLC1 wall returned ${fresh.size} room(s)")
                                if (fresh.isNotEmpty()) {
                                    rooms = fresh
                                    roomIdx = 0
                                    // Fresh pool → clean slate (a previously-zombied room id
                                    // won't recur; if it does, it gets one fair retry before
                                    // re-blacklist).
                                    badRooms.clear()
                                    startFails.clear()
                                    live = nextLiveRoom(rooms, roomIdx, now, badRooms)
                                }
                            }
                        }
                        if (live == null) {
                            state = TunnelState.DOWN
                            Logs.d("$TAG: no live room (pool empty/expired)")
                        } else {
                            val room = live.second
                            currentRoomId = room.roomId
                            // protect_path is only valid when the tun (hence the box's
                            // protect server) is up; in SOCKS-only mode a failed protect
                            // would close every socket, so gate it on VPN mode.
                            val protect = DataStore.serviceMode == Key.MODE_VPN
                            Logs.d("$TAG: start olcrtc ${room.service}/${room.roomId} (protect=$protect)")
                            // Peer mode: the helper brings up a tcp ygg peer endpoint and
                            // prints "READY peer tcp://…"; the coordinator AddPeers it → ygg's
                            // own routing egresses at the profile exit nodes.
                            val peerUrl = OlcrtcManager.start(room, localAddr, PLAN_B_DNS, protect, peer = true, onExit)
                            if (peerUrl != null) {
                                val url = "$peerUrl?priority=$OLCRTC_PEER_PRIORITY"
                                primaryCarrying = true
                                state = TunnelState.CARRYING
                                startFails.remove(room.roomId)
                                if (addedPeer == null) {
                                    // First bring-up: hand the (stable) peer to the
                                    // coordinator ONCE. The local addr never changes across
                                    // room rotations, so ygg keeps this peer and re-dials it.
                                    addedPeer = url
                                    onPeerUp(url)
                                    Logs.d("$TAG: olcrtc ygg peer up $url")
                                } else {
                                    Logs.d("$TAG: olcrtc helper re-up on stable endpoint (peer kept)")
                                }
                            } else {
                                state = TunnelState.DOWN
                                // Helper never reached READY. If it told us the room is gone
                                // (EXIT_CLASS=ROOM_DEAD — a carrier-auth 4xx, the farm-failover
                                // signature), retrying it is futile: blacklist immediately.
                                // Else (TRANSIENT / no marker / a hang) fall back to
                                // retry-then-blacklist so a flaky link doesn't drop a good room.
                                if (OlcrtcManager.lastExitClass(localAddr) == "ROOM_DEAD") {
                                    badRooms.add(room.roomId)
                                    startFails.remove(room.roomId)
                                    Logs.d("$TAG: room ${room.roomId} EXIT_CLASS=ROOM_DEAD → blacklist immediately (lets pool go dry → wall refresh)")
                                } else {
                                    val fails = (startFails[room.roomId] ?: 0) + 1
                                    startFails[room.roomId] = fails
                                    if (fails > START_FAIL_RETRIES) {
                                        badRooms.add(room.roomId)
                                        Logs.d("$TAG: helper never came up for room ${room.roomId} (${fails}× start-fail) → blacklist + rotate (lets pool go dry → wall refresh)")
                                    } else {
                                        Logs.d("$TAG: helper start-fail ${fails}/${START_FAIL_RETRIES + 1} for room ${room.roomId} → retry next eligible tick")
                                    }
                                }
                            }
                            // Advance the cursor regardless: on success it points at the room
                            // to rotate to next; on a failed start the next attempt skips it.
                            roomIdx = live.first + 1
                        }
                    }
                }

                // ── Always-hot bridge (2nd permanent olcrtc peer on OLCRTC_PEER_PORT_B) ──
                // A second helper on a DIFFERENT room is kept up CONTINUOUSLY as a hot
                // standby (not just pre-warmed before the primary's ~60s death). Both peers
                // rotate their rooms independently and phase-offset, so whenever one drops —
                // or the primary is too choppy to ever hold a steady carry — the other
                // already holds a live ygg route and the carry never gaps. The bridge only
                // leaves ygg while its OWN room rotates, which the primary covers in turn.
                // Best-effort: a failed bring-up degrades to single-peer behavior, never worse.
                val bridgeActive = OlcrtcManager.isActive(bridgeAddr)
                val bridgeHost = bridgePeer?.substringAfter("://")?.substringBefore("?")
                val bridgeCarrying = bridgeActive && (bridgeHost != null && peerCarrying(bridgeHost))

                // Bridge helper exited on its own (its room died) → drop the dead peer; the
                // block below re-warms it on the next eligible tick so it stays hot.
                if (bridgePeer != null && !bridgeActive) {
                    retireBridge("bridge helper gone")
                }
                // Zombie watchdog, mirror of the primary's: the bridge helper can stay
                // alive (listening, or holding a stale carrier session — the node-restart
                // incident signature) while its ygg peer is down. Without this the hot
                // spare sits dead silently and never rotates. Blacklist the room and
                // retire; the warm block below re-warms on a different room.
                if (bridgePeer != null && bridgeActive && !bridgeCarrying) {
                    if (bridgePeerDeadSince == 0L) bridgePeerDeadSince = now
                    if (now - bridgePeerDeadSince > PEER_DEAD_GRACE_MS) {
                        bridgeRoomId?.let { badRooms.add(it) }
                        Logs.d("$TAG: bridge helper alive but ygg peer not carrying (rx≤0) >${PEER_DEAD_GRACE_MS}ms → blacklist room $bridgeRoomId, retire zombie bridge")
                        retireBridge("ygg peer down >${PEER_DEAD_GRACE_MS}ms")
                    }
                } else {
                    bridgePeerDeadSince = 0L
                }
                // Keep it hot: whenever the bridge isn't up, bring it up on a DIFFERENT live
                // room as soon as one is available — no wait for the primary to hold a carry.
                // This is what covers the deeply-choppy primary windows where an age-gated
                // pre-warm could never fire.
                if (bridgePeer == null && now - lastBridgeAttemptMs >= BRIDGE_ATTEMPT_COOLDOWN_MS) {
                    lastBridgeAttemptMs = now
                    val live = nextLiveRoom(rooms, roomIdx, now, badRooms)
                    if (live != null && live.second.roomId != currentRoomId) {
                        val room = live.second
                        val protect = DataStore.serviceMode == Key.MODE_VPN
                        Logs.d("$TAG: warm bridge ${room.service}/${room.roomId} on $bridgeAddr (keep a 2nd peer hot)")
                        val peerUrl = OlcrtcManager.start(room, bridgeAddr, PLAN_B_DNS, protect, peer = true, bridgeOnExit)
                        if (peerUrl != null) {
                            val url = "$peerUrl?priority=$OLCRTC_BRIDGE_PRIORITY"
                            bridgePeer = url
                            bridgeRoomId = room.roomId
                            onPeerUp(url)
                            Logs.d("$TAG: bridge peer up $url")
                        } else {
                            // A dead room is unambiguous — blacklist it right away, same rule
                            // as the primary. Anything else may be a transient double-bootstrap,
                            // so leave room health to the primary loop and just move on.
                            val exitClass = OlcrtcManager.lastExitClass(bridgeAddr)
                            if (exitClass == "ROOM_DEAD") badRooms.add(room.roomId)
                            Logs.d("$TAG: bridge warm failed (exit_class=$exitClass) — will retry on the next room")
                        }
                        // Advance the cursor either way. Without this a start-failing room is
                        // re-picked every cooldown forever while the primary carries elsewhere
                        // (it only blacklists rooms it tries itself), so the bridge would never
                        // get hot — the exact case this block exists for.
                        roomIdx = live.first + 1
                    }
                }

                // state reflects EITHER peer carrying → the coordinator sees continuous carry
                // (no per-minute flap to DOWN, no needless vkturn promotion / lastResort churn).
                if (primaryCarrying || bridgeCarrying) state = TunnelState.CARRYING

                delay(POLL_MS)
            }
        }
    }

    override fun stop() {
        job?.cancel()
        job = null
        // Report both peers (primary + any bridge) down so the coordinator RemovePeers
        // them, then kill every helper. Capture before clearing so a concurrent onExit
        // can't double-report.
        val p = addedPeer
        val bp = bridgePeer
        addedPeer = null
        bridgePeer = null
        if (p != null) lastOnPeerDown?.let { try { it(p) } catch (_: Throwable) {} }
        if (bp != null) lastOnPeerDown?.let { try { it(bp) } catch (_: Throwable) {} }
        OlcrtcManager.stop()  // all slots (primary + bridge)
        state = TunnelState.OFF
    }

    // stop() needs the onPeerDown the coordinator passed to start(); stash it.
    @Volatile
    private var lastOnPeerDown: ((String) -> Unit)? = null

    // host → (last cumulative rx value, when it last MOVED). Tracks counter movement so
    // a frozen counter reads as dead instead of forever-carrying.
    private val rxSeen = HashMap<String, Pair<Long, Long>>()

    /**
     * True when the ygg peer at [host] is genuinely carrying. Two zombie signatures:
     *  - rx never grew past 0: dead WB room whose helper still accepts the re-dial
     *    (link-up, rx=0) — caught by requiring rx > 0;
     *  - rx FROZE at a non-zero value: the link passed its ygg handshake bytes and then
     *    went silent (seen live 2026-08-11 on an L2/MTU blackhole — every peer froze at
     *    ~2.8KB and a cumulative rx>0 check considered the corpse carrying forever, so
     *    rooms were never rotated) — caught by requiring the counter to have moved
     *    within RX_FROZEN_MS, unless the exit probe is green (no emergency: an idle
     *    healthy link must not get its scarce room reaped; under probe==0 the probe
     *    attempts themselves flow through the tunnel, so a healthy carrier keeps moving).
     * On top of a false result here the caller's PEER_DEAD_GRACE_MS still applies, so a
     * frozen zombie is reaped in ~RX_FROZEN_MS + PEER_DEAD_GRACE_MS.
     */
    private fun peerCarrying(host: String): Boolean {
        val rx = peerRx(host)
        if (rx <= 0) {
            rxSeen.remove(host)
            return false
        }
        val now = nowProvider()
        val prev = rxSeen[host]
        if (prev == null || prev.first != rx) {
            // Moved (or first sighting, or counter reset after a node restart) → carrying.
            rxSeen[host] = rx to now
            return true
        }
        return now - prev.second <= RX_FROZEN_MS || probeOk()
    }

    /**
     * Read the OLC1 room manifest off the shared VK directory wall via a VPN-protected
     * socket to api.vk.ru, and decrypt it with the cached [feedKey]. The only fresh-room
     * channel that survives a block (/sub is ygg-only). Returns empty on any failure.
     */
    private suspend fun fetchWallRooms(
        group: String,
        token: String,
        feedKey: String,
    ): List<OlcrtcRoom> = withContext(Dispatchers.IO) {
        try {
            val client = Libcore.newHttpClient().apply { modernTLS(); protectFromVpn() }
            try {
                val body = client.newRequest().apply {
                    setURL("https://api.vk.ru/method/wall.get")
                    setMethod("POST")
                    setHeader("Content-Type", "application/x-www-form-urlencoded")
                    setHeader("Origin", "https://vk.ru")
                    setHeader("Referer", "https://vk.ru/")
                    setContentString(
                        "owner_id=${URLEncoder.encode(group, "UTF-8")}" +
                            // count high: OLC1 is an edited fixed post; frequent VKT1
                            // hashfeed posts push it well below the newest few.
                            "&count=50&extended=0&v=5.199" +
                            "&access_token=${URLEncoder.encode(token, "UTF-8")}",
                    )
                }.execute()
                val raw = Util.getStringBox(body.contentString)
                val json = JSONObject(raw)
                val err = json.optJSONObject("error")
                if (err != null) {
                    Logs.d("$TAG: OLC1 wall.get VK error ${err.optInt("error_code")}: ${err.optString("error_msg")}")
                    return@withContext emptyList()
                }
                val items = json.optJSONObject("response")?.optJSONArray("items")
                if (items == null) {
                    Logs.d("$TAG: OLC1 wall.get: no items (resp len=${raw.length}, head=${raw.take(120)})")
                    return@withContext emptyList()
                }
                val prefixes = (0 until items.length()).map {
                    items.optJSONObject(it)?.optString("text")?.trim().orEmpty().take(5)
                }
                Logs.d("$TAG: OLC1 wall.get: ${items.length()} item(s), prefixes=$prefixes")
                var olc1 = 0
                for (i in 0 until items.length()) {
                    val text = items.optJSONObject(i)?.optString("text")?.trim().orEmpty()
                    if (text.startsWith("OLC1:")) {
                        olc1++
                        val parsed = OlcrtcFeed.parseFeed(text, feedKey)
                        Logs.d("$TAG: OLC1 wall.get: found OLC1 post (blob len=${text.length}) → parsed ${parsed.size} room(s)")
                        if (parsed.isNotEmpty()) return@withContext parsed
                    }
                }
                Logs.d("$TAG: OLC1 wall.get: ${items.length()} item(s), $olc1 OLC1-prefixed, 0 usable rooms")
                emptyList()
            } finally {
                client.close()
            }
        } catch (e: Throwable) {
            Logs.d("$TAG: OLC1 wall read failed: ${e.message}")
            emptyList()
        }
    }

    /**
     * First non-expired, non-blacklisted room at or after [fromIdx], scanning the whole
     * list once with wrap-around. Returns (absolute index, room) or null if none are
     * usable (expired or known-zombie) — which forces a wall refresh upstream.
     */
    private fun nextLiveRoom(
        rooms: List<OlcrtcRoom>,
        fromIdx: Int,
        nowMs: Long,
        badRooms: Set<String>,
    ): Pair<Int, OlcrtcRoom>? {
        if (rooms.isEmpty()) return null
        for (off in rooms.indices) {
            val i = (fromIdx + off) % rooms.size
            val r = rooms[i]
            if (!r.isExpired(nowMs) && r.roomId !in badRooms) return i to r
        }
        return null
    }
}
