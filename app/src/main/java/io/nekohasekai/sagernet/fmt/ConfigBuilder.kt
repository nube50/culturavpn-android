package io.nekohasekai.sagernet.fmt

import android.widget.Toast
import io.nekohasekai.sagernet.*
import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyEntity.Companion.TYPE_CONFIG
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.ConfigBuildResult.IndexEntity
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.buildSingBoxOutboundHysteriaBean
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.fmt.yggdrasil.YggdrasilBean
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.shadowsocks.buildSingBoxOutboundShadowsocksBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.socks.buildSingBoxOutboundSocksBean
import io.nekohasekai.sagernet.fmt.ssh.SSHBean
import io.nekohasekai.sagernet.fmt.ssh.buildSingBoxOutboundSSHBean
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.tuic.buildSingBoxOutboundTuicBean
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStandardV2RayBean
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.fmt.wireguard.buildSingBoxOutboundWireguardBean
import io.nekohasekai.sagernet.ktx.isIpAddress
import io.nekohasekai.sagernet.ktx.mkPort
import io.nekohasekai.sagernet.utils.PackageCache
import moe.matsuri.nb4a.*
import moe.matsuri.nb4a.SingBoxOptions.*
import moe.matsuri.nb4a.plugin.Plugins
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.anytls.buildSingBoxOutboundAnyTLSBean
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.proxy.shadowtls.ShadowTLSBean
import moe.matsuri.nb4a.proxy.shadowtls.buildSingBoxOutboundShadowTLSBean
import moe.matsuri.nb4a.utils.JavaUtil.gson
import moe.matsuri.nb4a.utils.Util
import moe.matsuri.nb4a.utils.listByLineOrComma
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

const val TAG_MIXED = "mixed-in"

const val TAG_PROXY = "proxy"
const val TAG_DIRECT = "direct"
const val TAG_BYPASS = "bypass"
const val TAG_BLOCK = "block"

// olcrtc Plan-B failover: when olcrtcEnabled, the default exit becomes a urltest
// group of the real ygg exit (TAG_PROXY_YGG) and a pre-wired olcrtc carrier-room
// SOCKS exit (TAG_PROXY_OLCRTC) bound at OLCRTC_SOCKS_PORT. The helper binds that
// fixed port only while Plan B is active; until then urltest skips it and the ygg
// path is used. OLCRTC_SOCKS_PORT is outside mkPort()'s ephemeral range, so it
// never collides. See olcrtc/ACTIVATION.md.
const val TAG_PROXY_YGG = "proxy-ygg"
const val TAG_PROXY_OLCRTC = "proxy-olcrtc"
const val OLCRTC_SOCKS_PORT = 11080

// Second olcrtc peer-mode bind port, for the seamless-rotation "bridge": a second
// helper on a different room runs here and overlaps the primary (11080) so the
// primary's ~60s room death never gaps the carry (make-before-break). Also outside
// mkPort()'s ephemeral range, so it never collides. Peer-mode only (no sing-box
// outbound wiring — the coordinator AddPeers it into ygg directly).
const val OLCRTC_PEER_PORT_B = 11081

const val LOCALHOST = "127.0.0.1"

// Per-role sentinel exit addresses (IPv6 documentation range, RFC 3849). The
// main/RU SOCKS outbounds target these fixed literals via the ygg transport
// detour; the Go SOCKS5 (handleSocks5) substitutes the role's currently-active
// failover node, so switching exit nodes never rebuilds the config (no reload).
// Must match sentinelMain/sentinelRU in libcore/yggdrasil_failover.go.
const val YGG_SENTINEL_MAIN = "2001:db8::1"
const val YGG_SENTINEL_RU = "2001:db8::2"

class ConfigBuildResult(
    var config: String,
    var externalIndex: List<IndexEntity>,
    var mainEntId: Long,
    var trafficMap: Map<String, List<ProxyEntity>>,
    var profileTagMap: Map<Long, String>,
    val selectorGroupId: Long,
) {
    data class IndexEntity(var chain: LinkedHashMap<Int, ProxyEntity>)
}

fun buildConfig(
    proxy: ProxyEntity, forTest: Boolean = false, forExport: Boolean = false
): ConfigBuildResult {

    if (proxy.type == TYPE_CONFIG) {
        val bean = proxy.requireBean() as ConfigBean
        if (bean.type == 0) {
            return ConfigBuildResult(
                bean.config,
                listOf(),
                proxy.id, //
                mapOf(TAG_PROXY to listOf(proxy)), //
                mapOf(proxy.id to TAG_PROXY), //
                -1L
            )
        }
    }

    val trafficMap = HashMap<String, List<ProxyEntity>>()
    val tagMap = HashMap<Long, String>()
    val globalOutbounds = HashMap<Long, String>()
    val selectorNames = ArrayList<String>()
    val group = SagerDatabase.groupDao.getById(proxy.groupId)

    fun ProxyEntity.resolveChainInternal(): MutableList<ProxyEntity> {
        val bean = requireBean()
        if (bean is ChainBean) {
            val beans = SagerDatabase.proxyDao.getEntities(bean.proxies)
            val beansMap = beans.associateBy { it.id }
            val beanList = ArrayList<ProxyEntity>()
            for (proxyId in bean.proxies) {
                val item = beansMap[proxyId] ?: continue
                beanList.addAll(item.resolveChainInternal())
            }
            return beanList.asReversed()
        }
        return mutableListOf(this)
    }

    fun selectorName(name_: String): String {
        var name = name_
        var count = 0
        while (selectorNames.contains(name)) {
            count++
            name = "$name_-$count"
        }
        selectorNames.add(name)
        return name
    }

    fun ProxyEntity.resolveChain(): MutableList<ProxyEntity> {
        val thisGroup = SagerDatabase.groupDao.getById(groupId)
        val frontProxy = thisGroup?.frontProxy?.let { SagerDatabase.proxyDao.getById(it) }
        val landingProxy = thisGroup?.landingProxy?.let { SagerDatabase.proxyDao.getById(it) }
        val list = resolveChainInternal()
        if (frontProxy != null) {
            list.add(frontProxy)
        }
        if (landingProxy != null) {
            list.add(0, landingProxy)
        }
        return list
    }

    val extraRules = if (forTest) listOf() else SagerDatabase.rulesDao.enabledRules()
    val extraProxies =
        if (forTest) mapOf() else SagerDatabase.proxyDao.getEntities(extraRules.mapNotNull { rule ->
            rule.outbound.takeIf { it > 0 && it != proxy.id }
        }.toHashSet().toList()).associateBy { it.id }
    val buildSelector = !forTest && group?.isSelector == true && !forExport
    val userDNSRuleList = mutableListOf<DNSRule_DefaultOptions>()
    val domainListDNSDirectForce = mutableListOf<String>()
    val bypassDNSBeans = hashSetOf<AbstractBean>()
    val isVPN = DataStore.serviceMode == Key.MODE_VPN
    val bind = if (!forTest && DataStore.allowAccess) "0.0.0.0" else LOCALHOST
    val remoteDns = DataStore.remoteDns.split("\n")
        .mapNotNull { dns -> dns.trim().takeIf { it.isNotBlank() && !it.startsWith("#") } }
    val directDNS = DataStore.directDns.split("\n")
        .mapNotNull { dns -> dns.trim().takeIf { it.isNotBlank() && !it.startsWith("#") } }
    val enableDnsRouting = DataStore.enableDnsRouting
    val useFakeDns = DataStore.enableFakeDns && !forTest
    val needSniff = DataStore.trafficSniffing > 0
    val needSniffOverride = DataStore.trafficSniffing == 2
    val externalIndexMap = ArrayList<IndexEntity>()
    val ipv6Mode = if (forTest) IPv6Mode.ENABLE else DataStore.ipv6Mode
    var yggDnsAddresses: List<String> = emptyList()
    var yggDnsDetour: String? = null

    fun genDomainStrategy(noAsIs: Boolean): String {
        return when {
            !noAsIs -> ""
            ipv6Mode == IPv6Mode.DISABLE -> "ipv4_only"
            ipv6Mode == IPv6Mode.PREFER -> "prefer_ipv6"
            ipv6Mode == IPv6Mode.ONLY -> "ipv6_only"
            else -> "prefer_ipv4"
        }
    }

    return MyOptions().apply {
        if (!forTest && DataStore.enableClashAPI) experimental = ExperimentalOptions().apply {
            clash_api = ClashAPIOptions().apply {
                external_controller = "127.0.0.1:9090"
                external_ui = "../files/yacd"
            }
        }

        log = LogOptions().apply {
            level = when (DataStore.logLevel) {
                0 -> "panic"
                1 -> "warn"
                2 -> "info"
                3 -> "debug"
                4 -> "trace"
                else -> "info"
            }
        }

        dns = DNSOptions().apply {
            servers = mutableListOf()
            rules = mutableListOf()
            independent_cache = true
            if (!DataStore.enableDnsCache) disable_cache = true
        }

        fun autoDnsDomainStrategy(s: String): String? {
            if (s.isNotEmpty()) {
                return s
            }
            return when (ipv6Mode) {
                IPv6Mode.DISABLE -> "ipv4_only"
                IPv6Mode.ENABLE -> "prefer_ipv4"
                IPv6Mode.PREFER -> "prefer_ipv6"
                IPv6Mode.ONLY -> "ipv6_only"
                else -> null
            }
        }

        inbounds = mutableListOf()

        if (!forTest) {
            if (isVPN) inbounds.add(Inbound_TunOptions().apply {
                type = "tun"
                tag = "tun-in"
                stack = when (DataStore.tunImplementation) {
                    TunImplementation.GVISOR -> "gvisor"
                    TunImplementation.SYSTEM -> "system"
                    else -> "mixed"
                }
                endpoint_independent_nat = true
                mtu = DataStore.mtu
                // sniff + domain_strategy are legacy inbound fields, removed in
                // sing-box 1.13; moved to route sniff/resolve rule actions below.
                when (ipv6Mode) {
                    IPv6Mode.DISABLE -> {
                        address = listOf(VpnService.PRIVATE_VLAN4_CLIENT + "/28")
                    }

                    IPv6Mode.ONLY -> {
                        address = listOf(VpnService.PRIVATE_VLAN6_CLIENT + "/126")
                    }

                    else -> {
                        address = listOf(
                            VpnService.PRIVATE_VLAN4_CLIENT + "/28",
                            VpnService.PRIVATE_VLAN6_CLIENT + "/126"
                        )
                    }
                }
            })
            inbounds.add(Inbound_MixedOptions().apply {
                type = "mixed"
                tag = TAG_MIXED
                listen = bind
                listen_port = DataStore.mixedPort
                // sniff + domain_strategy moved to route rule actions below.
            })
        }

        outbounds = mutableListOf()

        // init routing object
        route = RouteOptions().apply {
            auto_detect_interface = true
            rules = mutableListOf()
            rule_set = mutableListOf()
        }

        // returns outbound tag
        fun buildChain(
            chainId: Long, entity: ProxyEntity
        ): String {
            val profileList = entity.resolveChain()
            val chainTrafficSet = HashSet<ProxyEntity>().apply {
                plusAssign(profileList)
                add(entity)
            }

            var currentOutbound: SingBoxOption
            lateinit var pastOutbound: SingBoxOption
            lateinit var pastInboundTag: String
            var pastEntity: ProxyEntity? = null
            val externalChainMap = LinkedHashMap<Int, ProxyEntity>()
            externalIndexMap.add(IndexEntity(externalChainMap))
            val chainOutbounds = ArrayList<SingBoxOption>()

            // chainTagOut: v2ray outbound tag for this chain
            var chainTagOut = ""
            val chainTag = "c-$chainId"
            var muxApplied = false

            val defaultServerDomainStrategy = SingBoxOptionsUtil.domainStrategy("server")

            profileList.forEachIndexed { index, proxyEntity ->
                val bean = proxyEntity.requireBean()

                // tagOut: v2ray outbound tag for a profile
                // profile2 (in) (global)   tag g-(id)
                // profile1                 tag (chainTag)-(id)
                // profile0 (out)           tag (chainTag)-(id) / single: "proxy"
                var tagOut = "$chainTag-${proxyEntity.id}"

                // needGlobal: can only contain one?
                var needGlobal = false

                // first profile set as global
                if (index == profileList.lastIndex) {
                    needGlobal = true
                    tagOut = "g-" + proxyEntity.id
                    bypassDNSBeans += proxyEntity.requireBean()
                }

                // last profile set as "proxy"
                if (chainId == 0L && index == 0) {
                    tagOut = TAG_PROXY
                }

                // selector human readable name
                if (buildSelector && index == 0) {
                    tagOut = selectorName(bean.displayName())
                }


                // chain rules
                if (index > 0) {
                    // chain route/proxy rules
                    if (pastEntity!!.needExternal()) {
                        route.rules.add(Rule_DefaultOptions().apply {
                            inbound = listOf(pastInboundTag)
                            outbound = tagOut
                        })
                    } else {
                        pastOutbound._hack_config_map["detour"] = tagOut
                    }
                } else {
                    // index == 0 means last profile in chain / not chain
                    chainTagOut = tagOut
                }

                // now tagOut is determined
                if (needGlobal) {
                    globalOutbounds[proxyEntity.id]?.let {
                        if (index == 0) chainTagOut = it // single, duplicate chain
                        return@forEachIndexed
                    }
                    globalOutbounds[proxyEntity.id] = tagOut
                }

                if (proxyEntity.needExternal()) { // external outbound
                    val localPort = mkPort()
                    externalChainMap[localPort] = proxyEntity

                    if (bean is YggdrasilBean && bean.mainNodes.isNotBlank()) {
                        // Yggdrasil with remote SOCKS5 proxy:
                        // 1) Transport outbound → local Yggdrasil SOCKS5
                        // 2) Main outbound → remote proxy via transport
                        val transportTag = "$chainTag-ygg-${proxyEntity.id}"

                        outbounds.add(Outbound_SocksOptions().apply {
                            type = "socks"
                            _hack_config_map["tag"] = transportTag
                            server = LOCALHOST
                            server_port = localPort
                            network = "tcp"
                        })

                        // Direct access to Yggdrasil addresses (200::/7)
                        route.rules.add(Rule_DefaultOptions().apply {
                            ip_cidr = listOf("200::/7")
                            outbound = transportTag
                        })

                        // Route peer IPs through direct outbound so they bypass VPN tunnel
                        val peerIps = bean.peers.listByLineOrComma()
                            .mapNotNull { peer ->
                                try {
                                    val url = java.net.URI(peer)
                                    val host = url.host
                                    if (host != null && host.isIpAddress()) "$host/32" else null
                                } catch (_: Exception) {
                                    null
                                }
                            }
                            .distinct()
                        if (peerIps.isNotEmpty()) {
                            route.rules.add(0, Rule_DefaultOptions().apply {
                                ip_cidr = peerIps
                                outbound = TAG_DIRECT
                            })
                        }

                        if (bean.dns.isNotBlank()) {
                            yggDnsAddresses = bean.dns.split("\n", "\\n", ",")
                                .map { it.trim() }
                                .filter { it.isNotBlank() && !it.startsWith("#") }
                            yggDnsDetour = transportTag
                        }

                        // Main outbound: remote SOCKS5 via Yggdrasil transport.
                        // Targets the main sentinel; the Go SOCKS5 swaps in the
                        // active node from mainNodes (failover without reload).
                        currentOutbound = Outbound_SocksOptions().apply {
                            type = "socks"
                            server = YGG_SENTINEL_MAIN
                            server_port = bean.serverPort
                            detour = transportTag
                            network = "tcp"
                            // Optional auth — subscription-delivered.
                            if (!bean.serverUsername.isNullOrEmpty()) {
                                username = bean.serverUsername
                                password = bean.serverPassword ?: ""
                            }
                        }

                        // RuNet outbound: second SOCKS5 proxy for RuNet traffic
                        if (bean.ruNodes.isNotBlank()) {
                            val runetTag = "$chainTag-runet-${proxyEntity.id}"

                            outbounds.add(Outbound_SocksOptions().apply {
                                type = "socks"
                                _hack_config_map["tag"] = runetTag
                                // RU sentinel; Go SOCKS5 swaps in the active node from ruNodes.
                                server = YGG_SENTINEL_RU
                                server_port = bean.serverPort2
                                detour = transportTag
                                network = "tcp"
                                if (!bean.serverUsername2.isNullOrEmpty()) {
                                    username = bean.serverUsername2
                                    password = bean.serverPassword2 ?: ""
                                }
                            })

                            val ruleLines = bean.runetRules.split("\n")
                                .map { it.trim() }
                                .filter { it.isNotBlank() }

                            if (ruleLines.isNotEmpty()) {
                                val ruleSets = mutableListOf<RuleSet>()

                                val runetRouteRule = Rule_DefaultOptions().apply {
                                    val ruleSetList = mutableListOf<String>()
                                    val ipCidrList = mutableListOf<String>()
                                    val domainSuffixList = mutableListOf<String>()
                                    val domainList = mutableListOf<String>()
                                    val domainKeywordList = mutableListOf<String>()
                                    val domainRegexList = mutableListOf<String>()

                                    ruleLines.forEach { line ->
                                        when {
                                            line.startsWith("geoip:") -> ruleSetList.add(line)
                                            line.startsWith("geosite:") -> ruleSetList.add(line)
                                            line.contains("/") -> ipCidrList.add(line)
                                            line.startsWith("full:") -> domainList.add(line.removePrefix("full:").lowercase())
                                            line.startsWith("domain:") -> domainSuffixList.add(line.removePrefix("domain:").lowercase())
                                            line.startsWith("regexp:") -> domainRegexList.add(line.removePrefix("regexp:").lowercase())
                                            line.startsWith("keyword:") -> domainKeywordList.add(line.removePrefix("keyword:").lowercase())
                                            else -> domainSuffixList.add(line.lowercase())
                                        }
                                    }

                                    if (ruleSetList.isNotEmpty()) rule_set = ruleSetList
                                    if (ipCidrList.isNotEmpty()) ip_cidr = ipCidrList
                                    if (domainSuffixList.isNotEmpty()) domain_suffix = domainSuffixList
                                    if (domainList.isNotEmpty()) domain = domainList
                                    if (domainKeywordList.isNotEmpty()) domain_keyword = domainKeywordList
                                    if (domainRegexList.isNotEmpty()) domain_regex = domainRegexList

                                    if (rule_set != null) generateRuleSet(rule_set, ruleSets)
                                    outbound = runetTag
                                }

                                if (!runetRouteRule.checkEmpty()) {
                                    route.rules.add(runetRouteRule)
                                    route.rule_set.addAll(ruleSets)
                                }
                            }

                            // Overseas mode: blacklisted apps still enter the
                            // tunnel (VpnService skips disallowing them) and
                            // get routed to the RU node by package_name. The
                            // rule is added before the runet-by-domain rule
                            // above (effectively higher priority since route
                            // rules are evaluated top-down) — but order here
                            // doesn't matter because both end at runetTag.
                            if (DataStore.overseasMode) {
                                val blacklisted = DataStore.alwaysBypassApps
                                    .split('\n').map { it.trim() }
                                    .filter { it.isNotEmpty() }
                                if (blacklisted.isNotEmpty()) {
                                    route.rules.add(Rule_DefaultOptions().apply {
                                        package_name = blacklisted
                                        outbound = runetTag
                                    })
                                }
                            }
                        }
                    } else {
                        // Other external protocols or Yggdrasil without remote proxy
                        currentOutbound = Outbound_SocksOptions().apply {
                            type = "socks"
                            server = LOCALHOST
                            server_port = localPort
                            if (bean is YggdrasilBean) network = "tcp"
                        }
                        if (bean is YggdrasilBean && bean.dns.isNotBlank()) {
                            yggDnsAddresses = bean.dns.split("\n", "\\n", ",")
                                .map { it.trim() }
                                .filter { it.isNotBlank() && !it.startsWith("#") }
                            yggDnsDetour = tagOut
                        }
                    }
                } else {
                    // internal outbound

                    currentOutbound = when (bean) {
                        is ConfigBean -> CustomSingBoxOption(bean.config)

                        is ShadowTLSBean -> // before StandardV2RayBean
                            buildSingBoxOutboundShadowTLSBean(bean)

                        is StandardV2RayBean -> // http/trojan/vmess/vless
                            buildSingBoxOutboundStandardV2RayBean(bean)

                        is HysteriaBean ->
                            buildSingBoxOutboundHysteriaBean(bean)

                        is TuicBean ->
                            buildSingBoxOutboundTuicBean(bean)

                        is SOCKSBean ->
                            buildSingBoxOutboundSocksBean(bean)

                        is ShadowsocksBean ->
                            buildSingBoxOutboundShadowsocksBean(bean)

                        is WireGuardBean ->
                            buildSingBoxOutboundWireguardBean(bean)

                        is SSHBean ->
                            buildSingBoxOutboundSSHBean(bean)

                        is AnyTLSBean ->
                            buildSingBoxOutboundAnyTLSBean(bean)

                        else -> throw IllegalStateException("can't reach")
                    }

                    // internal mux
                    if (!muxApplied) {
                        val muxObj = proxyEntity.singMux()
                        if (muxObj != null && muxObj.enabled) {
                            muxApplied = true
                            currentOutbound._hack_config_map["multiplex"] = muxObj.asMap()
                        }
                    }
                }

                // internal & external
                currentOutbound.apply {
                    // udp over tcp
                    try {
                        val sUoT = bean.javaClass.getField("sUoT").get(bean)
                        if (sUoT is Boolean && sUoT) {
                            _hack_config_map["udp_over_tcp"] = true
                        }
                    } catch (_: Exception) {
                    }

                    // domain_strategy
                    pastEntity?.requireBean()?.apply {
                        // don't loopback
                        if (defaultServerDomainStrategy != "" && !serverAddress.isIpAddress()) {
                            domainListDNSDirectForce.add("full:$serverAddress")
                        }
                    }
                    _hack_config_map["domain_strategy"] =
                        if (forTest) "" else defaultServerDomainStrategy

                    _hack_config_map["tag"] = tagOut

                    _hack_custom_config = bean.customOutboundJson
                }

                // External proxy need a dokodemo-door inbound to forward the traffic
                // For external proxy software, their traffic must goes to v2ray-core to use protected fd.
                bean.finalAddress = bean.serverAddress
                bean.finalPort = bean.serverPort
                if (bean.canMapping() && proxyEntity.needExternal()) {
                    // With ss protect, don't use mapping
                    var needExternal = true
                    if (index == profileList.lastIndex) {
                        val pluginId = when (bean) {
                            is HysteriaBean -> if (bean.protocolVersion == 1) "hysteria-plugin" else "hysteria2-plugin"
                            else -> ""
                        }
                        if (Plugins.isUsingMatsuriExe(pluginId)) {
                            needExternal = false
                        } else if (Plugins.getPluginExternal(pluginId) != null) {
                            throw Exception("You are using an unsupported $pluginId, please download the correct plugin.")
                        }
                    }
                    if (needExternal) {
                        val mappingPort = mkPort()
                        bean.finalAddress = LOCALHOST
                        bean.finalPort = mappingPort

                        inbounds.add(Inbound_DirectOptions().apply {
                            type = "direct"
                            listen = LOCALHOST
                            listen_port = mappingPort
                            tag = "$chainTag-mapping-${proxyEntity.id}"

                            override_address = bean.serverAddress
                            override_port = bean.serverPort

                            pastInboundTag = tag

                            // no chain rule and not outbound, so need to set to direct
                            if (index == profileList.lastIndex) {
                                route.rules.add(Rule_DefaultOptions().apply {
                                    inbound = listOf(tag)
                                    outbound = TAG_DIRECT
                                })
                            }
                        })
                    }
                }

                outbounds.add(currentOutbound)
                chainOutbounds.add(currentOutbound)
                pastOutbound = currentOutbound
                pastEntity = proxyEntity
            }

            trafficMap[chainTagOut] = chainTrafficSet.toList()
            return chainTagOut
        }

        // build outbounds
        if (buildSelector) {
            val list = group.id.let { SagerDatabase.proxyDao.getByGroup(it) }
            list.forEach {
                tagMap[it.id] = buildChain(it.id, it)
            }
            outbounds.add(0, Outbound_SelectorOptions().apply {
                type = "selector"
                tag = TAG_PROXY
                default_ = tagMap[proxy.id]
                outbounds = tagMap.values.toList()
            })
        } else {
            buildChain(0, proxy)
            // olcrtc Plan-B failover needs NO sing-box outbound surgery: the helper
            // is an Yggdrasil PEER transport (OlcrtcFailback AddPeers it into the ygg
            // core, symmetric with VK-TURN), so the single ygg exit (TAG_PROXY) keeps
            // working and ygg's own routing egresses at the profile exit nodes. The
            // old SOCKS-exit/urltest wiring is gone (the holder is EgressYggOnly).
        }
        // build outbounds from route item
        extraProxies.forEach { (key, p) ->
            tagMap[key] = buildChain(key, p)
        }

        // apply user rules
        for (rule in extraRules) {
            if (rule.packages.isNotEmpty()) {
                PackageCache.awaitLoadSync()
            }
            val uidList = rule.packages.map {
                if (!isVPN) {
                    Toast.makeText(
                        SagerNet.application,
                        SagerNet.application.getString(R.string.route_need_vpn, rule.displayName()),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                PackageCache[it]?.takeIf { uid -> uid >= 1000 }
            }.toHashSet().filterNotNull()
            val ruleSets = mutableListOf<RuleSet>()

            val ruleObj = Rule_DefaultOptions().apply {
                if (uidList.isNotEmpty()) {
                    PackageCache.awaitLoadSync()
                    user_id = uidList
                }
                var domainList: List<String>? = null
                if (rule.domains.isNotBlank()) {
                    domainList = rule.domains.listByLineOrComma()
                    makeSingBoxRule(domainList, false)
                }
                if (rule.ip.isNotBlank()) {
                    makeSingBoxRule(rule.ip.listByLineOrComma(), true)
                }

                if (rule_set != null) generateRuleSet(rule_set, ruleSets)

                if (rule.port.isNotBlank()) {
                    port = mutableListOf<Int>()
                    port_range = mutableListOf<String>()
                    rule.port.listByLineOrComma().map {
                        if (it.contains(":")) {
                            port_range.add(it)
                        } else {
                            it.toIntOrNull()?.apply { port.add(this) }
                        }
                    }
                }
                if (rule.sourcePort.isNotBlank()) {
                    source_port = mutableListOf<Int>()
                    source_port_range = mutableListOf<String>()
                    rule.sourcePort.listByLineOrComma().map {
                        if (it.contains(":")) {
                            source_port_range.add(it)
                        } else {
                            it.toIntOrNull()?.apply { source_port.add(this) }
                        }
                    }
                }
                if (rule.network.isNotBlank()) {
                    network = listOf(rule.network)
                }
                if (rule.source.isNotBlank()) {
                    source_ip_cidr = rule.source.listByLineOrComma()
                }
                if (rule.protocol.isNotBlank()) {
                    protocol = rule.protocol.listByLineOrComma()
                }

                fun makeDnsRuleObj(): DNSRule_DefaultOptions {
                    return DNSRule_DefaultOptions().apply {
                        if (uidList.isNotEmpty()) user_id = uidList
                        domainList?.let { makeSingBoxRule(it) }
                    }
                }

                when (rule.outbound) {
                    -1L -> {
                        userDNSRuleList += makeDnsRuleObj().apply { server = "dns-direct" }
                    }

                    0L -> {
                        if (useFakeDns) userDNSRuleList += makeDnsRuleObj().apply {
                            server = "dns-fake"
                            inbound = listOf("tun-in")
                        }
                        userDNSRuleList += makeDnsRuleObj().apply {
                            server = "dns-remote"
                        }
                    }

                    -2L -> {
                        userDNSRuleList += makeDnsRuleObj().apply {
                            server = "dns-block"
                            disable_cache = true
                        }
                    }
                }

                outbound = when (val outId = rule.outbound) {
                    0L -> TAG_PROXY
                    -1L -> TAG_BYPASS
                    -2L -> TAG_BLOCK
                    else -> if (outId == proxy.id) TAG_PROXY else tagMap[outId] ?: ""
                }

                _hack_custom_config = rule.config
            }

            if (!ruleObj.checkEmpty()) {
                if (ruleObj.outbound.isNullOrBlank()) {
                    Toast.makeText(
                        SagerNet.application,
                        "Warning: " + rule.displayName() + ": A non-existent outbound was specified.",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    // block 改用新的写法
                    if (ruleObj.outbound == TAG_BLOCK) {
                        ruleObj.outbound = null
                        ruleObj.action = "reject"
                    }
                    route.rules.add(ruleObj)
                    route.rule_set.addAll(ruleSets)
                }
            }
        }

        // 对 rule_set tag 去重
        if (route.rule_set != null) {
            route.rule_set = route.rule_set.distinctBy { it.tag }
        }

        for (freedom in arrayOf(TAG_DIRECT, TAG_BYPASS)) outbounds.add(Outbound().apply {
            tag = freedom
            type = "direct"
        })

        // Bypass Lookup for the first profile
        bypassDNSBeans.forEach {
            var serverAddr = it.serverAddress

            if (it is ConfigBean) {
                var config = mutableMapOf<String, Any>()
                config = gson.fromJson(it.config, config.javaClass)
                config["server"]?.apply {
                    serverAddr = toString()
                }
            }

            if (!serverAddr.isIpAddress()) {
                domainListDNSDirectForce.add("full:${serverAddr}")
            }
        }

        remoteDns.forEach {
            var address = it
            if (address.contains("://")) {
                address = address.substringAfter("://")
            }
            "https://$address".toHttpUrlOrNull()?.apply {
                if (!host.isIpAddress()) {
                    domainListDNSDirectForce.add("full:$host")
                }
            }
        }

        dns.servers.add(DNSServerOptions().apply {
            address = "rcode://success"
            tag = "dns-block"
        })

        dns.servers.add(DNSServerOptions().apply {
            address = "local"
            tag = "dns-local"
            detour = TAG_DIRECT
        })

        if (directDNS.isEmpty()) throw Exception("No direct DNS, check your settings!")
        if (directDNS.size == 1) {
            // Single server — use legacy format (DoH/DoT/UDP all work)
            dns.servers.add(DNSServerOptions().apply {
                address = directDNS[0]
                tag = "dns-direct"
                detour = TAG_DIRECT
                address_resolver = "dns-local"
                strategy = autoDnsDomainStrategy(SingBoxOptionsUtil.domainStrategy(tag))
            })
        } else {
            // Multiple servers — use fallback transport (TCP DNS)
            dns.servers.add(DNSServerOptions().apply {
                type = "fallback"
                tag = "dns-direct"
                strategy = autoDnsDomainStrategy(SingBoxOptionsUtil.domainStrategy(tag))
                upstreams = directDNS.map { addr ->
                    SingBoxOptions.FallbackUpstream().apply {
                        // Extract plain IP from DoH/DoT URLs (e.g. https://9.9.9.9/dns-query → 9.9.9.9)
                        var cleaned = addr.trim()
                        if (cleaned.contains("://")) cleaned = cleaned.substringAfter("://")
                        // Remove path (e.g. /dns-query)
                        if (cleaned.contains("/")) cleaned = cleaned.substringBefore("/")
                        cleaned = cleaned.removeSurrounding("[", "]")
                        // Remove port for IPv4 (e.g. 1.1.1.1:53 → 1.1.1.1)
                        if (cleaned.contains(":") && !cleaned.contains("::")) {
                            cleaned = cleaned.substringBeforeLast(":")
                        }
                        server = cleaned
                        // No detour — uses default direct dialer
                    }
                }
            })
        }

        // Remote DNS servers: Yggdrasil DNS (if set) + global remoteDns as fallback.
        // Uses fallback transport to try multiple servers sequentially.
        if (!forTest) {
            // Collect upstream entries: address (plain IP) + detour
            data class UpstreamEntry(val address: String, val detour: String?)

            val upstreamEntries = mutableListOf<UpstreamEntry>()

            if (yggDnsAddresses.isNotEmpty()) {
                for (addr in yggDnsAddresses) {
                    // Strip URL scheme and brackets — fallback transport needs plain IPs
                    var cleaned = addr.trim()
                    if (cleaned.contains("://")) cleaned = cleaned.substringAfter("://")
                    cleaned = cleaned.removeSurrounding("[", "]")
                    // Remove port suffix if present (e.g., "1.1.1.1:53")
                    if (cleaned.contains(":") && !cleaned.contains("::")) {
                        // IPv4 with port
                        cleaned = cleaned.substringBeforeLast(":")
                    }
                    upstreamEntries.add(UpstreamEntry(cleaned, yggDnsDetour))
                }
                // Add global remoteDns as fallback (via proxy)
                for (addr in remoteDns) {
                    var cleaned = addr.trim()
                    if (cleaned.contains("://")) cleaned = cleaned.substringAfter("://")
                    cleaned = cleaned.removeSurrounding("[", "]")
                    if (cleaned.contains(":") && !cleaned.contains("::")) {
                        cleaned = cleaned.substringBeforeLast(":")
                    }
                    upstreamEntries.add(UpstreamEntry(cleaned, TAG_PROXY))
                }
            } else {
                // No Yggdrasil DNS — use global remoteDns via proxy
                for (addr in remoteDns) {
                    var cleaned = addr.trim()
                    if (cleaned.contains("://")) cleaned = cleaned.substringAfter("://")
                    cleaned = cleaned.removeSurrounding("[", "]")
                    if (cleaned.contains(":") && !cleaned.contains("::")) {
                        cleaned = cleaned.substringBeforeLast(":")
                    }
                    upstreamEntries.add(UpstreamEntry(cleaned, TAG_PROXY))
                }
            }

            if (upstreamEntries.isEmpty()) {
                throw Exception("No remote DNS, check your settings!")
            }

            if (upstreamEntries.size == 1) {
                // Single server — use legacy format (no fallback needed)
                val entry = upstreamEntries[0]
                val dnsAddr = if (entry.address.contains(":"))
                    "tcp://[${entry.address}]" else "tcp://${entry.address}"
                dns.servers.add(DNSServerOptions().apply {
                    address = dnsAddr
                    tag = "dns-remote"
                    address_resolver = "dns-direct"
                    if (entry.detour != null) detour = entry.detour
                    // No strategy — use as-is so IPv6-only domains (Yggdrasil/ALFIS) work
                })
            } else {
                // Multiple servers — use fallback transport
                dns.servers.add(DNSServerOptions().apply {
                    type = "fallback"
                    tag = "dns-remote"
                    // No strategy — use as-is so IPv6-only domains (Yggdrasil/ALFIS) work
                    upstreams = upstreamEntries.map { entry ->
                        SingBoxOptions.FallbackUpstream().apply {
                            server = entry.address
                            if (entry.detour != null) detour = entry.detour
                        }
                    }
                })
            }
        }

        dns.final_ = if (forTest) "dns-direct" else "dns-remote"
        route.final_ = TAG_PROXY

        // dns object user rules
        if (enableDnsRouting) {
            userDNSRuleList.forEach {
                if (!it.checkEmpty()) dns.rules.add(it)
            }
        }

        if (forTest) {
            dns.rules = listOf()
        } else {
            // built-in DNS rules
            route.rules.add(0, Rule_DefaultOptions().apply {
                protocol = listOf("dns")
                action = "hijack-dns"
            })
            route.rules.add(0, Rule_DefaultOptions().apply {
                port = listOf(53, 853)
                action = "hijack-dns"
            })
            // sing-box 1.13 removed the legacy inbound sniff/domain_strategy
            // fields; replace them with global sniff/resolve rule actions,
            // inserted ahead of everything so sniffing populates the domain
            // (and optional resolve maps it to IP) before routing runs.
            val domainStrategy = genDomainStrategy(DataStore.resolveDestination)
            if (domainStrategy.isNotEmpty()) {
                route.rules.add(0, Rule_DefaultOptions().apply {
                    action = "resolve"
                    strategy = domainStrategy
                })
            }
            if (needSniff) {
                route.rules.add(0, Rule_DefaultOptions().apply {
                    action = "sniff"
                })
            }
            if (DataStore.bypassLanInCore) {
                route.rules.add(Rule_DefaultOptions().apply {
                    outbound = TAG_BYPASS
                    ip_is_private = true
                })
            }
            // block mcast
            route.rules.add(Rule_DefaultOptions().apply {
                ip_cidr = listOf("224.0.0.0/3", "ff00::/8")
                source_ip_cidr = listOf("224.0.0.0/3", "ff00::/8")
                action = "reject"
            })
            // FakeDNS obj
            if (useFakeDns) {
                dns.fakeip = DNSFakeIPOptions().apply {
                    enabled = true
                    inet4_range = "198.18.0.0/15"
                    inet6_range = "fc00::/18"
                }
                dns.servers.add(DNSServerOptions().apply {
                    address = "fakeip"
                    tag = "dns-fake"
                    strategy = "ipv4_only"
                })
                dns.rules.add(DNSRule_DefaultOptions().apply {
                    inbound = listOf("tun-in")
                    server = "dns-fake"
                    disable_cache = true
                })
            }
            // avoid loopback
            dns.rules.add(0, DNSRule_DefaultOptions().apply {
                outbound = mutableListOf("any")
                server = "dns-direct"
            })
            // force bypass (always top DNS rule)
            if (domainListDNSDirectForce.isNotEmpty()) {
                dns.rules.add(0, DNSRule_DefaultOptions().apply {
                    makeSingBoxRule(domainListDNSDirectForce.toHashSet().toList())
                    server = "dns-direct"
                })
            }
        }

        if (!forTest) _hack_custom_config = DataStore.globalCustomConfig
    }.let {
        val configMap = it.asMap()
        Util.mergeJSON(configMap, proxy.requireBean().customConfigJson)
        ConfigBuildResult(
            gson.toJson(configMap),
            externalIndexMap,
            proxy.id,
            trafficMap,
            tagMap,
            if (buildSelector) group.id else -1L
        )
    }

}
