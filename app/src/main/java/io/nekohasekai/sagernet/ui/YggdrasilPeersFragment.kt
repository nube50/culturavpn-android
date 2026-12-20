package io.nekohasekai.sagernet.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.databinding.LayoutYggdrasilToolsBinding
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.ktx.runOnMainDispatcher
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

class YggdrasilPeersFragment : NamedFragment(R.layout.layout_yggdrasil_tools),
    SagerConnection.Callback {

    override fun name0() = "Yggdrasil"

    private val connection = SagerConnection(
        SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND, true
    )

    private var binding: LayoutYggdrasilToolsBinding? = null
    private var activePeerAdapter: ActivePeerAdapter? = null
    private var publicPeerAdapter: PublicPeerAdapter? = null
    private val handler = Handler(Looper.getMainLooper())
    private var autoRefreshRunning = false
    private var publicPeersExpanded = false
    private var publicPeersLoaded = false

    private val autoRefreshRunnable = object : Runnable {
        override fun run() {
            loadActivePeers()
            handler.postDelayed(this, 5000)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val b = LayoutYggdrasilToolsBinding.bind(view)
        binding = b

        // Active peers
        activePeerAdapter = ActivePeerAdapter()
        b.activePeersList.layoutManager = LinearLayoutManager(requireContext())
        b.activePeersList.adapter = activePeerAdapter
        b.activePeersRefreshBtn.setOnClickListener { loadActivePeers() }
        b.routeGraphRefreshBtn.setOnClickListener { loadActivePeers() }

        // Public peers
        publicPeerAdapter = PublicPeerAdapter()
        b.publicPeersList.layoutManager = LinearLayoutManager(requireContext())
        b.publicPeersList.adapter = publicPeerAdapter

        b.publicPeersHeader.setOnClickListener {
            publicPeersExpanded = !publicPeersExpanded
            b.publicPeersContent.visibility = if (publicPeersExpanded) View.VISIBLE else View.GONE
            if (publicPeersExpanded && !publicPeersLoaded) {
                loadPublicPeers()
            }
        }
        b.publicPeersRefreshBtn.setOnClickListener {
            if (!publicPeersExpanded) {
                publicPeersExpanded = true
                b.publicPeersContent.visibility = View.VISIBLE
            }
            publicPeersLoaded = false
            loadPublicPeers()
        }

        connection.connect(requireContext(), this)
    }

    override fun onResume() {
        super.onResume()
        startAutoRefresh()
    }

    override fun onPause() {
        stopAutoRefresh()
        super.onPause()
    }

    override fun onDestroyView() {
        stopAutoRefresh()
        connection.disconnect(requireContext())
        binding = null
        activePeerAdapter = null
        publicPeerAdapter = null
        super.onDestroyView()
    }

    private fun startAutoRefresh() {
        if (!autoRefreshRunning) {
            autoRefreshRunning = true
            handler.post(autoRefreshRunnable)
        }
    }

    private fun stopAutoRefresh() {
        autoRefreshRunning = false
        handler.removeCallbacks(autoRefreshRunnable)
    }

    // ── Active Peers ──

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
        if (state == BaseService.State.Connected) loadActivePeers()
    }

    override fun onServiceConnected(service: ISagerNetService) {
        val state = try {
            BaseService.State.values()[service.state]
        } catch (_: Exception) { BaseService.State.Stopped }
        if (state == BaseService.State.Connected) loadActivePeers()
    }

    override fun onServiceDisconnected() {}

    private fun loadActivePeers() {
        val service = connection.service ?: return
        runOnDefaultDispatcher {
            val json = try { service.yggdrasilPeers } catch (_: Exception) { null }
            val routingJson = try { service.yggdrasilRouting } catch (_: Exception) { null }
            val peers = parseActivePeers(json)

            // Parse routing to determine which peers are on active routes
            val routeKeys = parseRoutePeerKeys(routingJson)
            var selfAddress = ""
            // WAN peers ride the default network; when that's cellular (wifi
            // off) they're mobile-data too, same as the pinned twins. Multicast
            // LAN peers carry their real iface in sintf and are never cellular.
            val defaultIsCell = io.nekohasekai.sagernet.SagerNet.underlyingIsCellular()
            peers.forEach { peer ->
                peer.onRoute = peer.key in routeKeys
                peer.viaCell = peer.cell || (defaultIsCell && peer.sintf.isEmpty())
            }

            // Sort: UP first, then by latency (ascending), DOWN at bottom
            val sorted = peers.sortedWith(compareBy<ActivePeer> { !it.up }
                .thenBy { if (it.latencyMs > 0) it.latencyMs else Long.MAX_VALUE })

            // Parse self address and sessions (exit nodes) for graph
            val exitNodes = mutableListOf<io.nekohasekai.sagernet.widget.YggdrasilRouteGraphView.ExitNode>()
            try {
                val routingRoot = JSONObject(routingJson ?: "{}")
                for (key in routingRoot.keys()) {
                    val routing = routingRoot.getJSONObject(key)
                    val selfObj = routing.optJSONObject("self")
                    if (selfObj != null) {
                        selfAddress = selfObj.optString("address", "")
                    }
                    // Extract sessions as exit nodes with addresses
                    val sessions = routing.optJSONArray("sessions")
                    // Collect probe target addresses to determine exit type
                    val probes = routing.optJSONArray("probes")
                    val probeAddrs = mutableMapOf<String, String>() // address -> tag (main/ru)
                    if (probes != null) {
                        for (i in 0 until probes.length()) {
                            val p = probes.getJSONObject(i)
                            probeAddrs[p.optString("address")] = p.optString("tag")
                        }
                    }

                    if (sessions != null) {
                        for (i in 0 until sessions.length()) {
                            val s = sessions.getJSONObject(i)
                            val subnet = s.optString("subnet", "")
                            val rx = s.optLong("rx_bytes", 0)
                            val tx = s.optLong("tx_bytes", 0)
                            if (subnet.isNotEmpty() && (rx + tx > 0 || s.optLong("uptime_ms", 0) > 0)) {
                                // Second group of subnet IPv6 (e.g. "bbc" from "201:aaaa::")
                                val groups = subnet.split(":")
                                val secondGroup = if (groups.size >= 2 && groups[1].isNotEmpty()) groups[1] else "?"

                                // Match: check if any probe target's first two groups match session subnet
                                val subnetPrefix = groups.take(2).joinToString(":") // "201:aaaa"
                                var type = io.nekohasekai.sagernet.widget.YggdrasilRouteGraphView.ExitType.UNKNOWN
                                for ((probeAddr, tag) in probeAddrs) {
                                    val probeGroups = probeAddr.split(":")
                                    val probePrefix = probeGroups.take(2).joinToString(":") // "201:aaaa"
                                    if (subnetPrefix == probePrefix) {
                                        type = if (tag == "main")
                                            io.nekohasekai.sagernet.widget.YggdrasilRouteGraphView.ExitType.GLOBAL
                                        else
                                            io.nekohasekai.sagernet.widget.YggdrasilRouteGraphView.ExitType.RU
                                        break
                                    }
                                }
                                // Only show exit nodes that match known probe targets
                                if (type != io.nekohasekai.sagernet.widget.YggdrasilRouteGraphView.ExitType.UNKNOWN) {
                                    exitNodes.add(
                                        io.nekohasekai.sagernet.widget.YggdrasilRouteGraphView.ExitNode(
                                            label = secondGroup, address = subnet,
                                            type = type, rxBytes = rx, txBytes = tx
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {}

            // Build graph nodes. Label = the peer's ygg address suffix (same
            // ":xxxx" convention as the peer card); transport addr only as a
            // fallback while the handshake hasn't revealed the key yet.
            val graphNodes = sorted.map { peer ->
                val base = if (peer.address.isNotEmpty()) ":${peer.address.takeLast(4)}"
                else peer.uri.substringAfter("://").substringBefore("?").let {
                    if (it.length > 20) it.takeLast(20) else it
                }
                val label = if (peer.viaCell) "📶 $base" else base // 📶
                io.nekohasekai.sagernet.widget.YggdrasilRouteGraphView.PeerNode(
                    key = peer.key, uri = peer.uri, label = label,
                    rxBytes = peer.rxBytes, txBytes = peer.txBytes,
                    latencyMs = peer.latencyMs, up = peer.up,
                    onRoute = peer.onRoute, cell = peer.viaCell,
                    standby = peer.cell && !peer.onRoute, coords = peer.coords
                )
            }

            val finalSelfAddress = selfAddress
            val finalExitNodes = exitNodes.toList()
            runOnMainDispatcher {
                val b = binding ?: return@runOnMainDispatcher
                val upCount = sorted.count { it.up }
                b.activePeersCount.text = "$upCount/${sorted.size}"
                if (sorted.isEmpty()) {
                    b.activePeersEmpty.visibility = View.VISIBLE
                    b.activePeersList.visibility = View.GONE
                    b.routeGraphCard.visibility = View.GONE
                } else {
                    b.activePeersEmpty.visibility = View.GONE
                    b.activePeersList.visibility = View.VISIBLE
                    activePeerAdapter?.submitList(sorted)

                    // Update route graph
                    b.routeGraphCard.visibility = View.VISIBLE
                    b.routeGraphView.setData(finalSelfAddress, graphNodes, finalExitNodes)
                }
            }
        }
    }

    /**
     * Detect which peers are on active routes.
     * Strategy (in order):
     * 1. Traffic-based: peers with >5x median traffic
     * 2. Tree-walk: walk from session keys up the spanning tree to self
     * 3. Fallback: highest-traffic UP peer
     */
    private fun parseRoutePeerKeys(json: String?): Set<String> {
        if (json.isNullOrEmpty() || json == "{}") return emptySet()
        val routeKeys = mutableSetOf<String>()
        try {
            val root = JSONObject(json)
            for (instanceKey in root.keys()) {
                val routing = root.getJSONObject(instanceKey)
                val selfKey = routing.optJSONObject("self")?.optString("key") ?: continue
                val peers = routing.optJSONArray("peers") ?: continue
                val tree = routing.optJSONArray("tree")

                data class PeerTraffic(val key: String, val total: Long, val up: Boolean)
                val peerStats = mutableListOf<PeerTraffic>()
                for (i in 0 until peers.length()) {
                    val p = peers.getJSONObject(i)
                    peerStats.add(PeerTraffic(
                        p.optString("key"),
                        p.optLong("rx_bytes", 0) + p.optLong("tx_bytes", 0),
                        p.optBoolean("up")
                    ))
                }
                val peerKeySet = peerStats.map { it.key }.toSet()

                // 1. Traffic-based: peers with >5x median (only when there's real traffic)
                val upWithTraffic = peerStats.filter { it.up && it.total > 1000 }.sortedBy { it.total }
                if (upWithTraffic.size >= 2) {
                    val median = upWithTraffic[upWithTraffic.size / 2].total
                    val threshold = (median * 5).coerceAtLeast(10000)
                    for (p in upWithTraffic) {
                        if (p.total > threshold) routeKeys.add(p.key)
                    }
                }

                // 2. Tree-walk from sessions (works even with zero traffic after reconnect)
                if (routeKeys.isEmpty() && tree != null) {
                    val parentMap = mutableMapOf<String, String>()
                    for (i in 0 until tree.length()) {
                        val node = tree.getJSONObject(i)
                        parentMap[node.optString("key")] = node.optString("parent")
                    }
                    val sessions = routing.optJSONArray("sessions")
                    if (sessions != null) {
                        for (i in 0 until sessions.length()) {
                            var current = sessions.getJSONObject(i).optString("key")
                            val visited = mutableSetOf<String>()
                            while (current.isNotEmpty() && current != selfKey && current !in visited) {
                                visited.add(current)
                                if (current in peerKeySet) routeKeys.add(current)
                                current = parentMap[current] ?: break
                            }
                        }
                    }
                }

                // 3. Fallback: highest-traffic UP peer
                if (routeKeys.isEmpty()) {
                    val best = peerStats.filter { it.up }.maxByOrNull { it.total }
                    if (best != null) routeKeys.add(best.key)
                }
            }
        } catch (_: Exception) {}
        return routeKeys
    }

    private fun parseActivePeers(json: String?): List<ActivePeer> {
        if (json.isNullOrEmpty() || json == "{}") return emptyList()
        val result = mutableListOf<ActivePeer>()
        try {
            val root = JSONObject(json)
            for (key in root.keys()) {
                val arr = root.getJSONArray(key)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val coordsArr = obj.optJSONArray("coords")
                    val coords = if (coordsArr != null) {
                        (0 until coordsArr.length()).map { coordsArr.getLong(it) }
                    } else emptyList()
                    result.add(ActivePeer(
                        uri = obj.optString("uri"),
                        up = obj.optBoolean("up"),
                        inbound = obj.optBoolean("inbound"),
                        uptimeMs = obj.optLong("uptime_ms"),
                        rxBytes = obj.optLong("rx_bytes"),
                        txBytes = obj.optLong("tx_bytes"),
                        latencyMs = obj.optLong("latency_ms"),
                        priority = obj.optInt("priority"),
                        lastError = obj.optString("last_error"),
                        key = obj.optString("key"),
                        address = obj.optString("address"),
                        sintf = obj.optString("sintf"),
                        coords = coords
                    ))
                }
            }
        } catch (_: Exception) {}
        return result
    }

    // ── Public Peers ──

    private val baseUrl = "https://raw.githubusercontent.com/yggdrasil-network/public-peers/master"
    private val regions = listOf("europe", "asia", "north-america", "south-america", "africa", "mena", "oceania", "other")

    private fun loadPublicPeers() {
        publicPeersLoaded = true
        binding?.publicPeersProgress?.visibility = View.VISIBLE
        binding?.publicPeersError?.visibility = View.GONE

        runOnDefaultDispatcher {
            try {
                val peers = fetchAllPublicPeers()
                // Ping all peers in parallel
                pingPeers(peers)
                runOnMainDispatcher {
                    val b = binding ?: return@runOnMainDispatcher
                    b.publicPeersProgress.visibility = View.GONE
                    b.publicPeersCount.text = "${peers.size}"
                    publicPeerAdapter?.submitList(peers)
                }
            } catch (e: Exception) {
                runOnMainDispatcher {
                    val b = binding ?: return@runOnMainDispatcher
                    b.publicPeersProgress.visibility = View.GONE
                    b.publicPeersError.visibility = View.VISIBLE
                    b.publicPeersError.text = "${getString(R.string.yggdrasil_public_peers_error)}: ${e.message}"
                }
            }
        }
    }

    private fun fetchAllPublicPeers(): MutableList<PublicPeer> {
        val result = mutableListOf<PublicPeer>()
        for (region in regions) {
            try {
                val apiUrl = "https://api.github.com/repos/yggdrasil-network/public-peers/contents/$region"
                val json = URL(apiUrl).readText()
                val files = JSONArray(json)
                for (i in 0 until files.length()) {
                    val obj = files.getJSONObject(i)
                    if (obj.optString("type") != "file") continue
                    val name = obj.getString("name")
                    if (!name.endsWith(".md")) continue
                    val country = name.removeSuffix(".md")
                    try {
                        val md = URL("$baseUrl/$region/$name").readText()
                        val peerRegex = Regex("""`((?:tcp|tls|quic|ws|wss)://[^`]+)`""")
                        for (match in peerRegex.findAll(md)) {
                            val uri = match.groupValues[1].trim()
                            if (uri.isNotEmpty()) {
                                result.add(PublicPeer(uri, country, countryToFlag(country)))
                            }
                        }
                    } catch (_: Exception) {}
                }
            } catch (_: Exception) {}
        }
        return result
    }

    private fun pingPeers(peers: MutableList<PublicPeer>) {
        val threads = peers.map { peer ->
            Thread {
                peer.pingMs = tcpPing(peer.uri)
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        // Sort by ping: reachable first (ascending), then unreachable
        peers.sortWith(compareBy<PublicPeer> { if (it.pingMs < 0) Long.MAX_VALUE else it.pingMs })
    }

    private fun tcpPing(uri: String): Long {
        return try {
            val hostPort = uri.substringAfter("://").substringBefore("?").substringBefore("/")
            val host: String
            val port: Int
            if (hostPort.startsWith("[")) {
                host = hostPort.substringAfter("[").substringBefore("]")
                port = hostPort.substringAfter("]:").toIntOrNull() ?: 443
            } else {
                host = hostPort.substringBefore(":")
                port = hostPort.substringAfter(":").toIntOrNull() ?: 443
            }
            val start = System.currentTimeMillis()
            // Use underlying network to bypass VPN, otherwise we measure
            // latency to local sing-box proxy (~3ms) instead of real server
            val network = io.nekohasekai.sagernet.SagerNet.underlyingNetwork
            val sock = if (network != null) {
                network.socketFactory.createSocket()
            } else {
                Socket()
            }
            sock.use { s ->
                s.connect(InetSocketAddress(host, port), 3000)
            }
            System.currentTimeMillis() - start
        } catch (_: Exception) {
            -1L
        }
    }

    private fun addPeerToProfile(peer: PublicPeer) {
        runOnDefaultDispatcher {
            try {
                val profileId = DataStore.selectedProxy
                val profile = if (profileId > 0) SagerDatabase.proxyDao.getById(profileId) else null
                if (profile == null || profile.type != ProxyEntity.TYPE_YGGDRASIL) {
                    runOnMainDispatcher {
                        Toast.makeText(requireContext(), R.string.yggdrasil_public_peers_no_profile, Toast.LENGTH_LONG).show()
                    }
                    return@runOnDefaultDispatcher
                }
                val bean = profile.yggdrasilBean ?: run {
                    runOnMainDispatcher {
                        Toast.makeText(requireContext(), "Error: yggdrasilBean is null", Toast.LENGTH_SHORT).show()
                    }
                    return@runOnDefaultDispatcher
                }
                val current = bean.peers ?: ""
                val peerHost = peer.uri.substringAfter("://").substringBefore("?")
                if (current.split("\n").any { it.contains(peerHost) }) {
                    runOnMainDispatcher {
                        Toast.makeText(requireContext(), R.string.yggdrasil_public_peers_already, Toast.LENGTH_SHORT).show()
                    }
                    return@runOnDefaultDispatcher
                }
                val newPeer = if (peer.uri.contains("?")) "${peer.uri}&priority=10" else "${peer.uri}?priority=10"
                val updatedPeers = if (current.isBlank()) newPeer else "$current\n$newPeer"
                bean.peers = updatedPeers
                profile.yggdrasilBean = bean
                ProfileManager.updateProfile(profile)

                runOnMainDispatcher {
                    Toast.makeText(
                        requireContext(),
                        "${app.getString(R.string.yggdrasil_public_peers_added)}: $peerHost",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: Exception) {
                runOnMainDispatcher {
                    Toast.makeText(requireContext(), "Error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // ── Country → Flag ──

    private fun countryToFlag(country: String): String {
        val code = countryNameToCode[country.lowercase()] ?: return "\uD83C\uDF10" // 🌐
        return code.uppercase().map { char ->
            String(Character.toChars(0x1F1E6 - 'A'.code + char.code))
        }.joinToString("")
    }

    // ── Data Classes ──

    data class ActivePeer(
        val uri: String, val up: Boolean, val inbound: Boolean,
        val uptimeMs: Long, val rxBytes: Long, val txBytes: Long,
        val latencyMs: Long, val priority: Int, val lastError: String,
        val key: String = "", val address: String = "",
        val sintf: String = "",
        val coords: List<Long> = emptyList(),
        var onRoute: Boolean = false,
        // Rides mobile data: either a "net:cell"-pinned twin, or a regular WAN
        // peer while the default network itself is cellular (wifi off). Set in
        // loadActivePeers.
        var viaCell: Boolean = false
    ) {
        // Cellular standby twin (peer socket pinned to mobile data) — see the
        // cellularBackup profile option.
        val cell: Boolean get() = sintf == "net:cell"
    }

    data class PublicPeer(
        val uri: String, val country: String, val flag: String,
        var pingMs: Long = -1L
    )

    // ── Active Peer Adapter ──

    inner class ActivePeerAdapter : RecyclerView.Adapter<ActivePeerViewHolder>() {
        private var items = listOf<ActivePeer>()
        fun submitList(list: List<ActivePeer>) { items = list; notifyDataSetChanged() }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            ActivePeerViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.layout_peer_item, parent, false))
        override fun onBindViewHolder(holder: ActivePeerViewHolder, position: Int) = holder.bind(items[position])
        override fun getItemCount() = items.size
    }

    inner class ActivePeerViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val statusIndicator: TextView = view.findViewById(R.id.peer_status_indicator)
        private val uri: TextView = view.findViewById(R.id.peer_uri)
        private val direction: TextView = view.findViewById(R.id.peer_direction)
        private val uptime: TextView = view.findViewById(R.id.peer_uptime)
        private val latency: TextView = view.findViewById(R.id.peer_latency)
        private val traffic: TextView = view.findViewById(R.id.peer_traffic)
        private val error: TextView = view.findViewById(R.id.peer_error)
        private val detailsRow: View = view.findViewById(R.id.peer_details_row)
        private val yggAddr: TextView = view.findViewById(R.id.peer_ygg_addr)

        fun bind(peer: ActivePeer) {
            statusIndicator.text = when {
                !peer.up -> "\uD83D\uDD34"      // 🔴
                peer.onRoute -> "\u25B2"         // ▲ green triangle (on active route)
                else -> "\uD83D\uDFE2"           // 🟢
            }
            if (peer.onRoute && peer.up) {
                statusIndicator.setTextColor(0xFF4CAF50.toInt()) // green
            } else {
                statusIndicator.setTextColor(
                    itemView.context.getColor(android.R.color.white)
                )
            }
            uri.text = if (peer.viaCell) "📶 ${peer.uri}" else peer.uri // 📶 = rides mobile data
            detailsRow.visibility = View.VISIBLE
            val dir = if (peer.inbound) "\u2193 ${app.getString(R.string.yggdrasil_peer_inbound)}"
            else "\u2191 ${app.getString(R.string.yggdrasil_peer_outbound)}"
            direction.text = "$dir  Prior.:${peer.priority}"
            if (peer.up) {
                uptime.text = formatUptime(peer.uptimeMs)
                latency.text = "${peer.latencyMs} ms"
                error.visibility = View.GONE
            } else {
                uptime.text = ""
                latency.text = ""
                if (peer.lastError.isNotEmpty()) {
                    error.visibility = View.VISIBLE
                    error.text = peer.lastError
                } else error.visibility = View.GONE
            }
            val ctx = itemView.context
            traffic.text = "\u2193 ${Formatter.formatFileSize(ctx, peer.rxBytes)}  \u2191 ${Formatter.formatFileSize(ctx, peer.txBytes)}"

            // The peer's own ygg address: last 4 chars on the card, full address
            // (with copy) on tap. Empty until the link's handshake reveals the key.
            if (peer.address.isNotEmpty()) {
                yggAddr.text = ":${peer.address.takeLast(4)}"
                itemView.setOnClickListener {
                    com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
                        .setTitle(R.string.yggdrasil_peer_addr_title)
                        .setMessage(peer.address)
                        .setPositiveButton(android.R.string.copy) { _, _ ->
                            val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                            cm.setPrimaryClip(
                                android.content.ClipData.newPlainText("ygg", peer.address)
                            )
                            Toast.makeText(ctx, R.string.yggdrasil_peer_addr_copied, Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
                itemView.isClickable = true
            } else {
                yggAddr.text = ""
                itemView.setOnClickListener(null)
                itemView.isClickable = false
            }
        }

        private fun formatUptime(ms: Long): String {
            val s = ms / 1000; val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
            return if (h > 0) String.format("%d:%02d:%02d", h, m, sec) else String.format("%d:%02d", m, sec)
        }
    }

    // ── Public Peer Adapter ──

    inner class PublicPeerAdapter : RecyclerView.Adapter<PublicPeerViewHolder>() {
        private var items = listOf<PublicPeer>()
        fun submitList(list: List<PublicPeer>) { items = list; notifyDataSetChanged() }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            PublicPeerViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.layout_public_peer_item, parent, false))
        override fun onBindViewHolder(holder: PublicPeerViewHolder, position: Int) = holder.bind(items[position])
        override fun getItemCount() = items.size
    }

    inner class PublicPeerViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val flag: TextView = view.findViewById(R.id.public_peer_flag)
        private val uri: TextView = view.findViewById(R.id.public_peer_uri)
        private val ping: TextView = view.findViewById(R.id.public_peer_ping)
        private val addBtn: MaterialButton = view.findViewById(R.id.public_peer_add)

        fun bind(peer: PublicPeer) {
            flag.text = peer.flag
            uri.text = peer.uri
            ping.text = if (peer.pingMs >= 0) "${peer.pingMs} ms" else "timeout"
            ping.setTextColor(
                if (peer.pingMs in 0..100) 0xFF4CAF50.toInt()
                else if (peer.pingMs in 101..300) 0xFFFF9800.toInt()
                else 0xFFF44336.toInt()
            )
            addBtn.setOnClickListener { addPeerToProfile(peer) }
        }
    }

    companion object {
        val countryNameToCode = mapOf(
            "armenia" to "am", "australia" to "au", "austria" to "at",
            "brazil" to "br", "canada" to "ca", "china" to "cn",
            "czechia" to "cz", "egypt" to "eg", "finland" to "fi",
            "france" to "fr", "germany" to "de", "hungary" to "hu",
            "india" to "in", "indonesia" to "id", "iran" to "ir",
            "israel" to "il", "italy" to "it", "japan" to "jp",
            "kenya" to "ke", "korea" to "kr", "latvia" to "lv",
            "luxembourg" to "lu", "mexico" to "mx", "moldova" to "md",
            "netherlands" to "nl", "new zealand" to "nz", "nigeria" to "ng",
            "norway" to "no", "poland" to "pl", "romania" to "ro",
            "russia" to "ru", "singapore" to "sg", "slovakia" to "sk",
            "south africa" to "za", "spain" to "es", "sweden" to "se",
            "switzerland" to "ch", "taiwan" to "tw", "turkey" to "tr",
            "ukraine" to "ua", "united kingdom" to "gb", "united states" to "us",
            "vietnam" to "vn",
        )
    }
}
