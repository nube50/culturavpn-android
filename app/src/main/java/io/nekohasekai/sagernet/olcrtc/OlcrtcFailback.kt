package io.nekohasekai.sagernet.olcrtc

import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.LOCALHOST
import io.nekohasekai.sagernet.fmt.OLCRTC_SOCKS_PORT
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import libcore.Libcore
import libcore.YggdrasilInstance
import moe.matsuri.nb4a.utils.Util
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Plan-B failback controller for the olcrtc carrier-room exit.
 *
 * Runs IN PARALLEL with VK-TURN (which is driven from inside libcore). This is a
 * dedicated, UNCONDITIONAL `:bg` poller — deliberately NOT TrafficLooper's probe
 * poll, which is gated behind a foreground UI and so never fires for a background
 * failover. It watches the ygg probe and, when EVERY proxy node stays down
 * (`probeStatus == 0`) for a sustained window, execs the olcrtc helper bound to
 * [OLCRTC_SOCKS_PORT]. The urltest group pre-wired by the config builder (gated on
 * `olcrtcEnabled`) then auto-fails the default exit over to the carrier room. When
 * the ygg path recovers (`probeStatus > 0`) it tears the helper down; when the
 * helper exits or its room expires it rotates forward to the next non-expired
 * room while still in Plan B.
 *
 * Inert unless the profile is Yggdrasil AND `olcrtcEnabled` (server-gated, default
 * off) — armed by [io.nekohasekai.sagernet.bg.proto.ProxyInstance.launch].
 */
class OlcrtcFailback {

    companion object {
        private const val TAG = "OlcrtcFailback"
        private const val POLL_MS = 3_000L

        // Consecutive probeStatus==0 reads before we burn a real VK meet room.
        // A real carrier room is a scarce, TTL-bound resource, so we confirm the
        // outage is sustained (≈15s) rather than failing over on a transient ygg
        // blip (peers flap, probe lags right after a peer drop).
        private const val DOWN_STREAK_TO_ACTIVATE = 5

        // Don't re-attempt activation faster than this after a start/exit — spaces
        // out room-burning when a holder isn't answering, while staying responsive
        // to recovery (the probe is still polled every POLL_MS).
        private const val ATTEMPT_COOLDOWN_MS = 20_000L

        // RU-whitelisted resolver reachable under a block; the helper has no
        // /etc/resolv.conf so it needs one passed explicitly (see ACTIVATION.md).
        private const val PLAN_B_DNS = "77.88.8.8:53"

        // Don't hit the VK wall faster than this when refreshing the room pool
        // under a block — wall.get is a rate-limited VK API call (mirror the
        // hashfeed's caution). Only fires when the cached pool is exhausted.
        private const val WALL_FETCH_PERIOD_MS = 60_000L

        // ygg peer priority for the olcrtc tunnel. VK-TURN peers at 10 (primary);
        // olcrtc at 20 is a live BACKUP peer — ygg holds both at once, so olcrtc is
        // already-peered and takes over instantly if VK-TURN's relay dies.
        private const val OLCRTC_PEER_PRIORITY = 20
    }

    private var job: Job? = null

    // The ygg instance + the olcrtc peer URL currently AddPeer'd, so we can
    // RemovePeer on recovery / helper death / stop. @Volatile: the onExit callback
    // fires on the helper's wait thread, off the poll coroutine.
    @Volatile
    private var yggRef: YggdrasilInstance? = null

    @Volatile
    private var addedPeer: String? = null

    @Synchronized
    private fun dropPeer() {
        val p = addedPeer ?: return
        addedPeer = null
        try {
            yggRef?.removePeerURL(p)
            Logs.d("$TAG: removed olcrtc ygg peer $p")
        } catch (e: Throwable) {
            Logs.d("$TAG: removePeer failed: ${e.message}")
        }
    }

    /**
     * Start polling [ygg]. [roomsJson] is the subscription-cached `olcrtcRooms[]`
     * (a subscription update triggers a service reload, which re-arms us with a
     * fresh snapshot, so capturing it here is sufficient for v1). [nowProvider] is
     * injectable for tests.
     */
    fun start(
        scope: CoroutineScope,
        ygg: YggdrasilInstance,
        roomsJson: String,
        wallGroup: String = "",
        wallToken: String = "",
        feedKey: String = "",
        nowProvider: () -> Long = System::currentTimeMillis,
    ) {
        stop()
        yggRef = ygg
        val localAddr = "$LOCALHOST:$OLCRTC_SOCKS_PORT"
        if (parseOlcrtcRooms(roomsJson).isEmpty()) {
            Logs.d("$TAG: armed with no cached rooms — will refresh from the OLC1 wall under Plan B")
        }

        job = scope.launch {
            // Mutable: the /sub snapshot is only the seed. Under a block /sub is
            // unreachable (ygg-only), so when the cached pool runs dry we refresh
            // it from the OLC1 VK wall — the one fresh-room channel that survives
            // a block (reached over a protected socket to api.vk.ru).
            var rooms = parseOlcrtcRooms(roomsJson)
            var roomIdx = 0
            var downStreak = 0
            var lastAttemptMs = 0L
            var lastWallFetchMs = 0L

            // Helper died (room expired / holder dropped). roomIdx was already
            // advanced past the room we started, so the next eligible tick picks up
            // the next room on its own — fires from the helper's wait thread, so we
            // only log here and let the poll loop (which reads the @Volatile
            // OlcrtcManager.isActive) drive the restart.
            val onExit: (String) -> Unit = { reason ->
                // Helper died → its tcp peer endpoint is gone; drop the ygg peer so
                // ygg stops retrying a dead URL. Next tick rotates to the next room.
                dropPeer()
                Logs.d("$TAG: helper exited ($reason) → next tick rotates")
            }

            while (isActive) {
                // While olcrtc is carrying, the overlay (and the exit probe) becomes
                // reachable THROUGH the olcrtc peer — so probeStatus would read >0 and
                // naively look like "recovered", tearing down the very peer providing
                // connectivity (an oscillation). So when olcrtc is active, recovery =
                // a REAL peer returning (excluding our own olcrtc tunnel + vkturn's),
                // mirroring how VK-TURN gates its own deactivation.
                if (OlcrtcManager.isActive()) {
                    val host = addedPeer?.substringAfter("://")?.substringBefore("?").orEmpty()
                    val realUp = try { ygg.anyRealPeerUpExcept(host) } catch (_: Throwable) { false }
                    if (realUp) {
                        Logs.d("$TAG: real peer recovered → stop olcrtc")
                        dropPeer()
                        OlcrtcManager.stop()
                        roomIdx = 0
                        downStreak = 0
                    }
                    delay(POLL_MS)
                    continue
                }

                // olcrtc not active → probe-based Plan-B detection.
                val probe = try { ygg.probeStatus } catch (_: Throwable) { -1L }
                downStreak = if (probe == 0L) downStreak + 1 else 0
                val planB = downStreak >= DOWN_STREAK_TO_ACTIVATE

                if (!planB) {
                    roomIdx = 0
                    delay(POLL_MS)
                    continue
                }

                // Plan B: all proxy nodes down for a sustained window. Authoritative
                // liveness is OlcrtcManager.isActive (volatile-backed) — no local
                // flag, so a helper death on another thread can't wedge the restart.
                val now = nowProvider()
                if (!OlcrtcManager.isActive() && now - lastAttemptMs >= ATTEMPT_COOLDOWN_MS) {
                    lastAttemptMs = now
                    var live = nextLiveRoom(rooms, roomIdx, now)
                    // Cached pool exhausted under Plan B: /sub is unreachable, so
                    // pull a fresh room set off the OLC1 VK wall (rate-limited).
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
                                Logs.d("$TAG: refreshed ${rooms.size} room(s) from OLC1 wall under Plan B")
                                live = nextLiveRoom(rooms, roomIdx, now)
                            }
                        }
                    }
                    if (live == null) {
                        Logs.d("$TAG: Plan B (probe==0 ×$downStreak) but no live room (pool empty/expired)")
                    } else {
                        val room = live.second
                        // protect_path is only valid when the tun (hence the box's
                        // protect server) is up; in SOCKS-only mode a failed protect
                        // would close every socket, so gate it on VPN mode.
                        val protect = DataStore.serviceMode == Key.MODE_VPN
                        Logs.d("$TAG: Plan B → start olcrtc ${room.service}/${room.roomId} (protect=$protect)")
                        // Peer mode: the helper brings up a tcp ygg peer endpoint and
                        // prints "READY peer tcp://…"; ygg peers through it → ygg's own
                        // routing egresses at the profile exit nodes. No
                        // sing-box outbound surgery — just AddPeer (mirrors VK-TURN).
                        val peerUrl = OlcrtcManager.start(room, localAddr, PLAN_B_DNS, protect, peer = true, onExit)
                        if (peerUrl != null) {
                            val url = "$peerUrl?priority=$OLCRTC_PEER_PRIORITY"
                            try {
                                ygg.addPeerURL(url)
                                addedPeer = url
                                Logs.d("$TAG: AddPeer'd olcrtc ygg peer $url")
                            } catch (e: Throwable) {
                                Logs.d("$TAG: addPeer failed: ${e.message} — tearing helper down")
                                OlcrtcManager.stop()
                            }
                        }
                        // Advance the cursor regardless of outcome: on success it
                        // points at the room to rotate to next; on a failed start the
                        // next attempt skips the bad room instead of looping it.
                        roomIdx = live.first + 1
                    }
                }

                delay(POLL_MS)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        dropPeer()
        OlcrtcManager.stop()
        yggRef = null
    }

    /**
     * Read the OLC1 room manifest off the shared VK directory wall (the same group
     * VKT1 uses) via a VPN-protected socket to api.vk.ru, and decrypt it with the
     * cached [feedKey]. The ONLY fresh-room channel that survives a block (/sub is
     * ygg-only). Returns empty on any failure → caller keeps its current rooms.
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
     * First non-expired room at or after [fromIdx], scanning the whole list once
     * with wrap-around. Returns (absolute index, room) or null if none are live.
     */
    private fun nextLiveRoom(
        rooms: List<OlcrtcRoom>,
        fromIdx: Int,
        nowMs: Long,
    ): Pair<Int, OlcrtcRoom>? {
        if (rooms.isEmpty()) return null
        for (off in rooms.indices) {
            val i = (fromIdx + off) % rooms.size
            val r = rooms[i]
            if (!r.isExpired(nowMs)) return i to r
        }
        return null
    }
}
