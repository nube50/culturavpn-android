package io.nekohasekai.sagernet.utils

import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.ktx.Logs
import libcore.Libcore
import moe.matsuri.nb4a.utils.Util
import org.json.JSONArray
import org.json.JSONObject

data class SubscriptionResult(
    val updated: Boolean = false,
    val needsAppUpdate: Boolean = false,
    val minAppVersion: String? = null,
    /** True iff the fetch couldn't reach the server or the body wasn't usable —
     *  the caller may want to retry after a short backoff. */
    val failed: Boolean = false,
)

object YggdrasilSubscription {

    /**
     * JSON format:
     * {
     *   "version": 2,
     *   "minAppVersion": "1.6.4",
     *
     *   // Profile fields (Yggdrasil config)
     *   "name": "Yggdrasil 06",
     *   "peers": ["tls://1.2.3.4:5678", ...],
     *   "dns": ["201:aaaa::53", ...],
     *   "serverAddress": "201:aaaa::1",
     *   "serverPort": 40000,
     *   "serverAddress2": "201:bbbb::1",
     *   "serverPort2": 40000,
     *   "runetRules": "geoip:ru,geosite:category-ru",
     *   "enableMulticast": false,
     *   "cellularBackup": false,
     *   "mssClamp": true,
     *
     *   // VK-TURN failback (hashes rotated server-side by the pool-manager)
     *   "vkturnEnabled": true,
     *   "vkturnPeer": "1.2.3.4:56000",
     *   "vkturnHashes": ["hash1", "hash2"],
     *   "vkturnPassword": "...",
     *   "vkturnWorkers": 9,
     *
     *   // Global app settings (optional)
     *   "global": {
     *     "proxyMode": "all" | "on" | "bypass" | "off",
     *     "proxyApps": ["com.app1", "com.app2"],
     *     "addProxyApps": ["com.new.app"],
     *     "removeProxyApps": ["com.old.app"],
     *     "bypassApps": ["com.bank.app"],
     *     "addBypassApps": ["com.new.bypass"],
     *     "removeBypassApps": ["com.old.bypass"],
     *     "remoteDns": ["1.1.1.1", "8.8.8.8"],
     *     "directDns": ["77.88.8.88", "8.8.8.8"],
     *     "enableFakeDns": false,
     *     "enableDnsRouting": true,
     *     "enableDnsCache": true,
     *     "trafficSniffing": 1,
     *     "ipv6Mode": 1,
     *     "bypassLan": true
     *   }
     * }
     */
    /**
     * Fetch and apply the config subscription. [urlOverride] selects which URL
     * of the (newline) subscription list to try; when null the primary (line 0)
     * is used. The caller owns the cross-URL failover (see ProxyInstance):
     * SubscriptionResult.failed is set ONLY on a transport failure (the server
     * couldn't be reached) — any HTTP response (including 404) counts as reached
     * and does not trigger failover.
     */
    suspend fun updateProfile(profileId: Long, urlOverride: String? = null): SubscriptionResult {
        val entity = SagerDatabase.proxyDao.getById(profileId)
            ?: return SubscriptionResult()
        if (entity.type != ProxyEntity.TYPE_YGGDRASIL) return SubscriptionResult()
        val bean = entity.yggdrasilBean ?: return SubscriptionResult()
        val url = (urlOverride ?: firstSubscriptionUrl(bean.subscriptionUrl)).trim()
        if (url.isEmpty()) return SubscriptionResult()

        // A transport failure (DNS/dial/TLS/timeout — no HTTP response) is the
        // only "failed" outcome; it feeds the caller's 2-strike URL failover.
        val response = try {
            Logs.d("YggSubscription: fetching $url")
            val client = Libcore.newHttpClient().apply { modernTLS() }
            client.newRequest().apply { setURL(url) }.executeKeepStatus()
        } catch (e: Exception) {
            Logs.w("YggSubscription: transport failure: ${e.message}")
            return SubscriptionResult(failed = true)
        }
        if (response.statusCode != 200) {
            // Reached the server but no usable config (e.g. 404). NOT a transport
            // failure — stay on this URL, just no update this round.
            Logs.d("YggSubscription: $url -> HTTP ${response.statusCode} (reached, no update)")
            return SubscriptionResult()
        }

        try {
            val json = JSONObject(Util.getStringBox(response.contentString))

            // Check minAppVersion
            val currentVersion = BuildConfig.VERSION_NAME.substringBefore(" ")
            if (json.has("minAppVersion")) {
                val minVersion = json.getString("minAppVersion")
                if (compareVersions(currentVersion, minVersion) < 0) {
                    Logs.d("YggSubscription: app too old ($currentVersion < $minVersion)")
                    return SubscriptionResult(needsAppUpdate = true, minAppVersion = minVersion)
                }
            }

            // Check config version
            if (json.has("version")) {
                val remoteVersion = json.getInt("version")
                if (remoteVersion <= (bean.subscriptionVersion ?: 0)) {
                    Logs.d("YggSubscription: config up to date (v${bean.subscriptionVersion})")
                    return SubscriptionResult()
                }
            }

            val (meaningfulUpdated, seedsUpdated) = updateProfileFields(json, bean)
            var profileUpdated = meaningfulUpdated
            var volatileUpdated = seedsUpdated
            val globalUpdated = if (json.has("global")) {
                val g = json.getJSONObject("global")
                // configFeedUrl lives on this profile, not in the shared list,
                // so a config switch swaps it instead of accumulating feeds.
                if (g.has("configFeedUrl")) {
                    val v = g.getString("configFeedUrl").trim()
                    if (v != (bean.configFeedUrl ?: "")) {
                        bean.configFeedUrl = v
                        profileUpdated = true
                    }
                }
                // logoDataUrl is the per-config brand mark. Server omits the
                // key when no logo is attached; we mirror that by clearing
                // any previously stamped value so a removal on the operator
                // side propagates to the cards. The value lives on the
                // Yggdrasil bean only — never auto-stamped onto other beans
                // in the group, since the group can hold profiles from
                // unrelated subscriptions and manually imported entries.
                val newLogo = if (g.has("logoDataUrl"))
                    g.getString("logoDataUrl").trim()
                else ""
                if (newLogo != (bean.logoDataUrl ?: "")) {
                    bean.logoDataUrl = newLogo
                    profileUpdated = true
                }
                applyGlobalSettings(g)
            } else false

            // Record the config version (advances the freshness gate above so we don't
            // re-process the same version next time). A version BUMP ALONE is NOT a
            // reason to reload — the server bumps it (a timestamp) on every room/hash
            // rotation. Only an actual meaningful field change reloads; persist the new
            // version via the volatile path so it's saved without a restart.
            if (json.has("version")) {
                val remoteVersion = json.getInt("version")
                if (remoteVersion != (bean.subscriptionVersion ?: 0)) {
                    bean.subscriptionVersion = remoteVersion
                    volatileUpdated = true
                }
            }

            if (profileUpdated) {
                ProfileManager.updateProfile(entity)
                signalUiRefresh()
                Logs.d("YggSubscription: profile updated to v${bean.subscriptionVersion}")
            } else if (volatileUpdated) {
                // Persist the refreshed failback seeds (rooms/hashes) for the next cold
                // start, but DON'T reload the service — the running transports already
                // refresh these at runtime. Avoids the phantom "config bump" restart.
                ProfileManager.updateProfile(entity)
                Logs.d("YggSubscription: refreshed volatile seeds/version (no reload)")
            }
            if (globalUpdated) {
                Logs.d("YggSubscription: global settings updated")
            }

            // Add non-Yggdrasil profiles from subscription
            val profilesAdded = if (json.has("addProfiles")) {
                addProfiles(json.getJSONArray("addProfiles"), entity.groupId)
            } else 0

            if (profilesAdded > 0) {
                signalUiRefresh()
                Logs.d("YggSubscription: added $profilesAdded new profiles")
            }

            return SubscriptionResult(updated = profileUpdated || globalUpdated || profilesAdded > 0)
        } catch (e: Exception) {
            // Reached the server (HTTP 200) but the body wasn't usable. Not a
            // transport failure — don't trigger URL failover, just skip.
            Logs.w("YggSubscription: parse/apply failed: ${e.message}")
            return SubscriptionResult()
        }
    }

    /** First non-blank, non-comment URL of a newline subscription list. */
    private fun firstSubscriptionUrl(list: String?): String {
        if (list == null) return ""
        return list.split("\n").map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: ""
    }

    private fun signalUiRefresh() {
        try {
            java.io.File(SagerNet.application.cacheDir, "subscription_flag")
                .writeText("${System.currentTimeMillis()}")
        } catch (_: Exception) {}
    }

    /**
     * Add profiles from URI strings. Skip duplicates by serverAddress:serverPort.
     * Returns number of profiles added.
     */
    private suspend fun addProfiles(arr: JSONArray, groupId: Long): Int {
        val existingProfiles = SagerDatabase.proxyDao.getByGroup(groupId)
        val existingAddresses = existingProfiles.map {
            val bean = it.requireBean()
            "${bean.serverAddress}:${bean.serverPort}"
        }.toSet()

        var added = 0
        for (i in 0 until arr.length()) {
            try {
                val uri = arr.getString(i)
                val beans = RawUpdater.parseRaw(uri) ?: continue
                for (bean in beans) {
                    val addr = "${bean.serverAddress}:${bean.serverPort}"
                    if (addr in existingAddresses) continue
                    ProfileManager.createProfile(groupId, bean)
                    added++
                }
            } catch (e: Exception) {
                Logs.w("YggSubscription: failed to add profile: ${e.message}")
            }
        }
        return added
    }

    private fun jsonArrayToNewlineString(arr: JSONArray): String {
        return (0 until arr.length()).joinToString("\n") { arr.getString(it) }
    }

    /**
     * Build a newline node list from a subscription value that is either a JSON
     * array of "host:port" entries (the new ordered failover list) or a single
     * address string paired with a separate port field (legacy single-node
     * form). IPv6 single addresses are bracketed so the list parser is
     * unambiguous. Returns null when the address key is absent.
     */
    private fun nodeListFrom(json: JSONObject, addrKey: String, portKey: String, fallbackPort: Int): String? {
        if (!json.has(addrKey)) return null
        val v = json.get(addrKey)
        if (v is JSONArray) return jsonArrayToNewlineString(v)
        val addr = json.getString(addrKey).trim()
        if (addr.isEmpty()) return ""
        val port = if (json.has(portKey)) json.getInt(portKey) else fallbackPort
        return if (addr.contains(":") && !addr.startsWith("[")) "[$addr]:$port" else "$addr:$port"
    }

    /**
     * Returns (meaningfulUpdated, volatileUpdated). meaningfulUpdated → reload the
     * service. volatileUpdated covers the auto-rotated failback seeds (olcrtcRooms,
     * vkturnHashes) which the server churns constantly and which the running transports
     * already refresh at runtime (olcrtc from the OLC1 wall, vkturn from the hash
     * directory) — so a fresh seed is persisted for the next cold start but must NOT
     * trigger a disruptive service restart (that was firing on every reconnect and
     * looked like a phantom config bump).
     */
    private fun updateProfileFields(json: JSONObject, bean: io.nekohasekai.sagernet.fmt.yggdrasil.YggdrasilBean): Pair<Boolean, Boolean> {
        var updated = false
        var volatileUpdated = false

        if (json.has("peers")) {
            val newPeers = jsonArrayToNewlineString(json.getJSONArray("peers"))
            if (newPeers != bean.peers) { bean.peers = newPeers; updated = true }
        }
        if (json.has("dns")) {
            val v = if (json.get("dns") is JSONArray) jsonArrayToNewlineString(json.getJSONArray("dns"))
                    else json.getString("dns")
            if (v != bean.dns) { bean.dns = v; updated = true }
        }
        // Exit-node lists. serverAddress / serverAddress2 may be a JSON array of
        // "host:port" (or "[ipv6]:port") entries — the ordered failover list,
        // line 0 = primary — or the legacy single string paired with a separate
        // serverPort / serverPort2. Either form lands in mainNodes / ruNodes;
        // syncMirrors() then realigns the legacy single fields with line 0.
        var nodesChanged = false
        nodeListFrom(json, "serverAddress", "serverPort", bean.serverPort ?: 1080)?.let { list ->
            if (list != bean.mainNodes) { bean.mainNodes = list; nodesChanged = true; updated = true }
        }
        nodeListFrom(json, "serverAddress2", "serverPort2", bean.serverPort2 ?: 1080)?.let { list ->
            if (list != bean.ruNodes) { bean.ruNodes = list; nodesChanged = true; updated = true }
        }
        if (nodesChanged) bean.syncMirrors()
        // Optional SOCKS5 auth. Absent keys clear the stored value so a
        // server that drops auth requirements can undo it via subscription.
        for ((jsonKey, setter) in listOf<Pair<String, (String) -> Unit>>(
            "serverUsername" to { v -> if (v != bean.serverUsername) { bean.serverUsername = v; updated = true } },
            "serverPassword" to { v -> if (v != bean.serverPassword) { bean.serverPassword = v; updated = true } },
            "serverUsername2" to { v -> if (v != bean.serverUsername2) { bean.serverUsername2 = v; updated = true } },
            "serverPassword2" to { v -> if (v != bean.serverPassword2) { bean.serverPassword2 = v; updated = true } },
        )) {
            val v = if (json.has(jsonKey)) json.optString(jsonKey) else ""
            setter(v)
        }
        if (json.has("runetRules")) {
            val v = if (json.get("runetRules") is JSONArray)
                jsonArrayToNewlineString(json.getJSONArray("runetRules"))
            else json.getString("runetRules")
            if (v != bean.runetRules) { bean.runetRules = v; updated = true }
        }
        if (json.has("enableMulticast")) {
            val v = json.getBoolean("enableMulticast")
            if (v != bean.enableMulticast) { bean.enableMulticast = v; updated = true }
        }
        // Cellular backup uplink: standby twin ygg links over the cellular
        // network. Operator-toggleable via subscription; a change reloads the
        // service (the network request + twins are wired at service start).
        if (json.has("cellularBackup")) {
            val v = json.getBoolean("cellularBackup")
            if (v != bean.cellularBackup) { bean.cellularBackup = v; updated = true }
        }
        // Reactive MSS clamp: on by default; the subscription can switch it off
        // as an escape hatch on a network where the detector misfires.
        if (json.has("mssClamp")) {
            val v = json.getBoolean("mssClamp")
            if (v != bean.mssClamp) { bean.mssClamp = v; updated = true }
        }
        // VK-TURN failback config. The operator rotates the call-hash pool
        // server-side (see vkturn pool-manager) and ships the current hashes
        // here, so clients always have fresh ones without an APK update.
        if (json.has("vkturnEnabled")) {
            val v = json.getBoolean("vkturnEnabled")
            if (v != bean.vkturnEnabled) { bean.vkturnEnabled = v; updated = true }
        }
        if (json.has("vkturnPeer")) {
            val v = json.getString("vkturnPeer")
            if (v != bean.vkturnPeer) { bean.vkturnPeer = v; updated = true }
        }
        if (json.has("vkturnHashes")) {
            val v = if (json.get("vkturnHashes") is JSONArray)
                (0 until json.getJSONArray("vkturnHashes").length())
                    .joinToString(",") { json.getJSONArray("vkturnHashes").getString(it) }
            else json.getString("vkturnHashes")
            // Volatile: VK call hashes rotate server-side as calls expire; vkturn
            // refreshes them at runtime via the hash directory. Persist the seed, no reload.
            if (v != bean.vkturnHashes) { bean.vkturnHashes = v; volatileUpdated = true }
        }
        if (json.has("vkturnPassword")) {
            val v = json.getString("vkturnPassword")
            if (v != bean.vkturnPassword) { bean.vkturnPassword = v; updated = true }
        }
        if (json.has("vkturnWorkers")) {
            val v = json.getInt("vkturnWorkers")
            if (v != bean.vkturnWorkers) { bean.vkturnWorkers = v; updated = true }
        }
        // VK hash-directory group + read token: lets the failback tunnel refresh
        // dead hashes over VK (an unblockable channel), breaking the bootstrap
        // deadlock without depending on any of our own IPs.
        if (json.has("vkturnHashGroup")) {
            val v = json.getString("vkturnHashGroup")
            if (v != bean.vkturnHashGroup) { bean.vkturnHashGroup = v; updated = true }
        }
        if (json.has("vkturnHashToken")) {
            val v = json.getString("vkturnHashToken")
            if (v != bean.vkturnHashToken) { bean.vkturnHashToken = v; updated = true }
        }
        // olcrtc Plan-B exit (WebRTC carrier rooms). olcrtcRooms is an array of
        // {service,roomId,key,transport,expiresAt}; stored verbatim as JSON.
        // olcrtcFeedKey decrypts the OLC1 wall feed (cached for use when blocked,
        // same posture as vkturnPassword).
        if (json.has("olcrtcEnabled")) {
            val v = json.getBoolean("olcrtcEnabled")
            if (v != bean.olcrtcEnabled) { bean.olcrtcEnabled = v; updated = true }
        }
        if (json.has("olcrtcRooms")) {
            val v = json.getJSONArray("olcrtcRooms").toString()
            // Volatile: carrier rooms have a short TTL and rotate server-side; the
            // olcrtc transport refreshes them at runtime from the OLC1 wall. Persist
            // the seed, no reload.
            if (v != bean.olcrtcRooms) { bean.olcrtcRooms = v; volatileUpdated = true }
        }
        if (json.has("olcrtcFeedKey")) {
            val v = json.getString("olcrtcFeedKey")
            if (v != bean.olcrtcFeedKey) { bean.olcrtcFeedKey = v; updated = true }
        }
        if (json.has("name")) {
            val v = json.getString("name")
            if (v != bean.name) { bean.name = v; updated = true }
        }
        // Let the server hand out a new self-URL — clients then migrate to it
        // automatically on the next cycle. Useful when the subscription host
        // moves to a new Yggdrasil address.
        if (json.has("subscriptionUrl")) {
            // String or array — the server can hand out an ordered list of self
            // URLs (line 0 = primary); clients migrate to it on the next cycle.
            val v = if (json.get("subscriptionUrl") is JSONArray)
                jsonArrayToNewlineString(json.getJSONArray("subscriptionUrl"))
            else json.getString("subscriptionUrl")
            if (v.isNotBlank() && v != bean.subscriptionUrl) {
                bean.subscriptionUrl = v
                updated = true
            }
        }
        return updated to volatileUpdated
    }

    private fun applyGlobalSettings(global: JSONObject): Boolean {
        var updated = false

        // Proxy mode: "all" (no per-app), "on" (whitelist), "bypass" (blacklist), "off"
        if (global.has("proxyMode")) {
            when (global.getString("proxyMode")) {
                "all", "off" -> {
                    if (DataStore.proxyApps) { DataStore.proxyApps = false; updated = true }
                }
                "on" -> {
                    if (!DataStore.proxyApps || DataStore.bypass) {
                        DataStore.proxyApps = true; DataStore.bypass = false; updated = true
                    }
                }
                "bypass" -> {
                    if (!DataStore.proxyApps || !DataStore.bypass) {
                        DataStore.proxyApps = true; DataStore.bypass = true; updated = true
                    }
                }
            }
        }

        // Proxy app list — set, add, remove
        if (global.has("proxyApps")) {
            val apps = jsonArrayToNewlineString(global.getJSONArray("proxyApps"))
            if (apps != DataStore.individual) { DataStore.individual = apps; updated = true }
        }
        if (global.has("addProxyApps")) {
            val current = DataStore.individual.split("\n").filter { it.isNotBlank() }.toMutableSet()
            val add = (0 until global.getJSONArray("addProxyApps").length()).map { global.getJSONArray("addProxyApps").getString(it) }
            if (current.addAll(add)) { DataStore.individual = current.joinToString("\n"); updated = true }
        }
        if (global.has("removeProxyApps")) {
            val current = DataStore.individual.split("\n").filter { it.isNotBlank() }.toMutableSet()
            val remove = (0 until global.getJSONArray("removeProxyApps").length()).map { global.getJSONArray("removeProxyApps").getString(it) }
            if (current.removeAll(remove.toSet())) { DataStore.individual = current.joinToString("\n"); updated = true }
        }

        // Bypass (always-direct) app list — set, add, remove
        if (global.has("bypassApps")) {
            val apps = jsonArrayToNewlineString(global.getJSONArray("bypassApps"))
            if (apps != DataStore.alwaysBypassApps) { DataStore.alwaysBypassApps = apps; updated = true }
        }
        if (global.has("addBypassApps")) {
            val current = DataStore.alwaysBypassApps.split("\n").filter { it.isNotBlank() }.toMutableSet()
            val add = (0 until global.getJSONArray("addBypassApps").length()).map { global.getJSONArray("addBypassApps").getString(it) }
            if (current.addAll(add)) { DataStore.alwaysBypassApps = current.joinToString("\n"); updated = true }
        }
        if (global.has("removeBypassApps")) {
            val current = DataStore.alwaysBypassApps.split("\n").filter { it.isNotBlank() }.toMutableSet()
            val remove = (0 until global.getJSONArray("removeBypassApps").length()).map { global.getJSONArray("removeBypassApps").getString(it) }
            if (current.removeAll(remove.toSet())) { DataStore.alwaysBypassApps = current.joinToString("\n"); updated = true }
        }

        // DNS
        if (global.has("remoteDns")) {
            val v = jsonArrayToNewlineString(global.getJSONArray("remoteDns"))
            if (v != DataStore.remoteDns) { DataStore.remoteDns = v; updated = true }
        }
        if (global.has("directDns")) {
            val v = jsonArrayToNewlineString(global.getJSONArray("directDns"))
            if (v != DataStore.directDns) { DataStore.directDns = v; updated = true }
        }
        if (global.has("enableFakeDns")) {
            val v = global.getBoolean("enableFakeDns")
            if (v != DataStore.enableFakeDns) { DataStore.enableFakeDns = v; updated = true }
        }
        if (global.has("enableDnsRouting")) {
            val v = global.getBoolean("enableDnsRouting")
            if (v != DataStore.enableDnsRouting) { DataStore.enableDnsRouting = v; updated = true }
        }
        if (global.has("enableDnsCache")) {
            val v = global.getBoolean("enableDnsCache")
            if (v != DataStore.enableDnsCache) { DataStore.enableDnsCache = v; updated = true }
        }

        // Network
        if (global.has("trafficSniffing")) {
            val v = global.getInt("trafficSniffing")
            if (v != DataStore.trafficSniffing) { DataStore.trafficSniffing = v; updated = true }
        }
        if (global.has("ipv6Mode")) {
            val v = global.getInt("ipv6Mode")
            if (v != DataStore.ipv6Mode) { DataStore.ipv6Mode = v; updated = true }
        }
        if (global.has("bypassLan")) {
            val v = global.getBoolean("bypassLan")
            if (v != DataStore.bypassLan) { DataStore.bypassLan = v; updated = true }
        }

        // Logging — applied at next app start (Libcore.initCore reads these
        // once, so a refresh while running has no immediate effect).
        if (global.has("logLevel")) {
            val v = global.getInt("logLevel")
            if (v != DataStore.logLevel) { DataStore.logLevel = v; updated = true }
        }
        if (global.has("logBufSize")) {
            val v = global.getInt("logBufSize")
            if (v != DataStore.logBufSize) { DataStore.logBufSize = v; updated = true }
        }

        // Support
        if (global.has("supportAddress")) {
            val v = global.getString("supportAddress")
            if (v != DataStore.supportAddress) { DataStore.supportAddress = v; updated = true }
        }
        if (global.has("supportAuthorizedKeys")) {
            val v = when (val raw = global.get("supportAuthorizedKeys")) {
                is org.json.JSONArray -> (0 until raw.length()).joinToString("\n") { raw.getString(it) }
                else -> raw.toString()
            }
            if (v != DataStore.supportAuthorizedKeys) { DataStore.supportAuthorizedKeys = v; updated = true }
        }

        // News feed URLs. The client supports a newline-separated list — a
        // user typically subscribes to a global app feed, the active profile's
        // own feed, and any extras. Subscription delivery is additive: the
        // value(s) shipped here are merged into whatever is already in the
        // user's list, dedup'd by exact URL match. Removing a feed is left to
        // the user (manual edit in Settings).
        val incoming = mutableListOf<String>()
        if (global.has("newsUrl")) {
            when (val raw = global.get("newsUrl")) {
                is org.json.JSONArray ->
                    (0 until raw.length()).mapNotNullTo(incoming) {
                        raw.optString(it).takeIf { s -> s.isNotBlank() }?.trim()
                    }
                else -> raw.toString().trim().takeIf { it.isNotBlank() }
                    ?.lines()?.mapNotNullTo(incoming) { it.trim().takeIf { s -> s.isNotEmpty() } }
            }
        }
        if (incoming.isNotEmpty()) {
            val current = DataStore.newsUrl.orEmpty().lineSequence()
                .map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            var changed = false
            for (url in incoming) {
                if (url !in current) { current += url; changed = true }
            }
            if (changed) {
                DataStore.newsUrl = current.joinToString("\n")
                updated = true
            }
        }

        return updated
    }

    private fun compareVersions(a: String, b: String): Int {
        val pa = a.split(".").map { it.toIntOrNull() ?: 0 }
        val pb = b.split(".").map { it.toIntOrNull() ?: 0 }
        val len = maxOf(pa.size, pb.size)
        for (i in 0 until len) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va - vb
        }
        return 0
    }
}
