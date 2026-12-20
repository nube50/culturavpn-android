package io.nekohasekai.sagernet.bg.proto

import android.os.SystemClock
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.AbstractInstance
import io.nekohasekai.sagernet.bg.GuardedProcessPool
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.ConfigBuildResult
import io.nekohasekai.sagernet.fmt.buildConfig
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.buildHysteria1Config
import io.nekohasekai.sagernet.fmt.mieru.MieruBean
import io.nekohasekai.sagernet.fmt.mieru.buildMieruConfig
import io.nekohasekai.sagernet.fmt.naive.NaiveBean
import io.nekohasekai.sagernet.fmt.naive.buildNaiveConfig
import io.nekohasekai.sagernet.fmt.trojan_go.TrojanGoBean
import io.nekohasekai.sagernet.fmt.trojan_go.buildTrojanGoConfig
import io.nekohasekai.sagernet.fmt.yggdrasil.YggdrasilBean
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.plugin.PluginManager
import kotlinx.coroutines.*
import libcore.BoxInstance
import libcore.Libcore
import moe.matsuri.nb4a.net.LocalResolverImpl
import android.net.wifi.WifiManager
import java.io.File

abstract class BoxInstance(
    val profile: ProxyEntity
) : AbstractInstance {

    lateinit var config: ConfigBuildResult
    lateinit var box: BoxInstance

    val pluginPath = hashMapOf<String, PluginManager.InitResult>()
    val pluginConfigs = hashMapOf<Int, Pair<Int, String>>()
    val externalInstances = hashMapOf<Int, AbstractInstance>()
    val yggdrasilInstances = ArrayList<libcore.YggdrasilInstance>()
    val yggdrasilInstanceMap = HashMap<Long, libcore.YggdrasilInstance>()
    private var multicastLock: WifiManager.MulticastLock? = null
    private var cellularCallback: android.net.ConnectivityManager.NetworkCallback? = null
    open lateinit var processes: GuardedProcessPool
    private var cacheFiles = ArrayList<File>()
    fun isInitialized(): Boolean {
        return ::config.isInitialized && ::box.isInitialized
    }

    protected fun initPlugin(name: String): PluginManager.InitResult {
        return pluginPath.getOrPut(name) { PluginManager.init(name)!! }
    }

    protected open fun buildConfig() {
        config = buildConfig(profile)
    }

    protected open suspend fun loadConfig() {
        box = Libcore.newSingBoxInstance(config.config, LocalResolverImpl)
    }

    open suspend fun init() {
        buildConfig()
        for ((chain) in config.externalIndex) {
            chain.entries.forEachIndexed { index, (port, profile) ->
                when (val bean = profile.requireBean()) {
                    is TrojanGoBean -> {
                        initPlugin("trojan-go-plugin")
                        pluginConfigs[port] = profile.type to bean.buildTrojanGoConfig(port)
                    }

                    is MieruBean -> {
                        initPlugin("mieru-plugin")
                        pluginConfigs[port] = profile.type to bean.buildMieruConfig(port)
                    }

                    is NaiveBean -> {
                        initPlugin("naive-plugin")
                        pluginConfigs[port] = profile.type to bean.buildNaiveConfig(port)
                    }

                    is HysteriaBean -> {
                        initPlugin("hysteria-plugin")
                        pluginConfigs[port] = profile.type to bean.buildHysteria1Config(port) {
                            File(
                                app.cacheDir, "hysteria_" + SystemClock.elapsedRealtime() + ".ca"
                            ).apply {
                                parentFile?.mkdirs()
                                cacheFiles.add(this)
                            }
                        }
                    }

                    is YggdrasilBean -> {
                        // Yggdrasil runs in-process via libcore, no plugin init needed
                    }
                }
            }
        }
        loadConfig()
    }

    override fun launch() {
        // TODO move, this is not box
        val cacheDir = File(SagerNet.application.cacheDir, "tmpcfg")
        cacheDir.mkdirs()

        for ((chain) in config.externalIndex) {
            chain.entries.forEachIndexed { index, (port, profile) ->
                val bean = profile.requireBean()
                val needChain = index != chain.size - 1
                val (profileType, config) = pluginConfigs[port] ?: (0 to "")

                when {
                    externalInstances.containsKey(port) -> {
                        externalInstances[port]!!.launch()
                    }

                    bean is TrojanGoBean -> {
                        val configFile = File(
                            cacheDir, "trojan_go_" + SystemClock.elapsedRealtime() + ".json"
                        )
                        configFile.parentFile?.mkdirs()
                        configFile.writeText(config)
                        cacheFiles.add(configFile)

                        val commands = mutableListOf(
                            initPlugin("trojan-go-plugin").path, "-config", configFile.absolutePath
                        )

                        processes.start(commands)
                    }

                    bean is MieruBean -> {
                        val configFile = File(
                            cacheDir, "mieru_" + SystemClock.elapsedRealtime() + ".json"
                        )

                        configFile.parentFile?.mkdirs()
                        configFile.writeText(config)
                        cacheFiles.add(configFile)

                        val envMap = mutableMapOf<String, String>()
                        envMap["MIERU_CONFIG_JSON_FILE"] = configFile.absolutePath
                        envMap["MIERU_PROTECT_PATH"] = "protect_path"

                        val commands = mutableListOf(
                            initPlugin("mieru-plugin").path, "run",
                        )

                        processes.start(commands, envMap)
                    }

                    bean is NaiveBean -> {
                        val configFile = File(
                            cacheDir, "naive_" + SystemClock.elapsedRealtime() + ".json"
                        )

                        configFile.parentFile?.mkdirs()
                        configFile.writeText(config)
                        cacheFiles.add(configFile)

                        val envMap = mutableMapOf<String, String>()

                        if (bean.certificates.isNotBlank()) {
                            val certFile = File(
                                cacheDir, "naive_" + SystemClock.elapsedRealtime() + ".crt"
                            )

                            certFile.parentFile?.mkdirs()
                            certFile.writeText(bean.certificates)
                            cacheFiles.add(certFile)

                            envMap["SSL_CERT_FILE"] = certFile.absolutePath
                        }

                        val commands = mutableListOf(
                            initPlugin("naive-plugin").path, configFile.absolutePath
                        )

                        processes.start(commands, envMap)
                    }

                    bean is HysteriaBean -> {
                        val configFile = File(
                            cacheDir, "hysteria_" + SystemClock.elapsedRealtime() + ".json"
                        )

                        configFile.parentFile?.mkdirs()
                        configFile.writeText(config)
                        cacheFiles.add(configFile)

                        val commands = mutableListOf(
                            initPlugin("hysteria-plugin").path,
                            "--no-check",
                            "--config",
                            configFile.absolutePath,
                            "--log-level",
                            if (DataStore.logLevel > 0) "trace" else "warn",
                            "client"
                        )

                        if (bean.protocol == HysteriaBean.PROTOCOL_FAKETCP) {
                            commands.addAll(0, listOf("su", "-c"))
                        }

                        processes.start(commands)
                    }

                    bean is YggdrasilBean -> {
                        val peersJson = com.google.gson.Gson().toJson(
                            bean.peers.split("\n").filter { it.isNotBlank() }
                        )
                        val enableMcast = bean.enableMulticast == true
                        val yggInstance = Libcore.newYggdrasil(
                            bean.privateKey, peersJson, port.toLong(), enableMcast
                        )

                        // VK-TURN failback: the Kotlin PlanBCoordinator (ProxyInstance)
                        // now owns vkturn whenever it is enabled — WITH or without
                        // WB-streams — driving StartVkturn directly and the 🅱️ indicator.
                        // The legacy in-process self-driving loop (setVkturnFailback →
                        // manageVkturnFailback) is therefore NOT wired here: two
                        // controllers managing one tunnel fight over it (observed: the Go
                        // loop carried vkturn but left the UI badge dark because it doesn't
                        // touch PlanBStatus). Single owner = the coordinator.
                        if (enableMcast && multicastLock == null) {
                            val wifiManager = SagerNet.application
                                .getSystemService(android.content.Context.WIFI_SERVICE) as WifiManager
                            multicastLock = wifiManager.createMulticastLock("yggdrasil").apply {
                                setReferenceCounted(false)
                                acquire()
                            }
                        }
                        val fwdPorts = bean.forwardedPorts ?: ""
                        if (fwdPorts.isNotBlank()) {
                            runCatching { yggInstance.startYggPortForwards(fwdPorts) }
                                .onFailure { android.util.Log.e("BoxInstance", "portforward start: $it") }
                        }
                        // Support SSH server: only when user has enabled access and
                        // the subscription/operator provided at least one pubkey.
                        val supportKeys = DataStore.supportAuthorizedKeys.orEmpty()
                        if (DataStore.supportAccessEnabled && supportKeys.isNotBlank()) {
                            val logPath = File(SagerNet.application.cacheDir, "simbabox.log").absolutePath
                            runCatching {
                                val newSeed = yggInstance.startSupportSSH(
                                    DataStore.supportHostKey.orEmpty(),
                                    supportKeys,
                                    DataStore.supportSshPort.toLong(),
                                    logPath,
                                )
                                if (newSeed != DataStore.supportHostKey) {
                                    DataStore.supportHostKey = newSeed
                                }
                            }.onFailure {
                                android.util.Log.e("BoxInstance", "support ssh start: $it")
                            }
                        }
                        // Arm the exit-node failover groups BEFORE box.start()
                        // so the Go SOCKS5 knows the per-role sentinels from the
                        // first connection. Empty lists leave a role unmanaged.
                        runCatching {
                            yggInstance.registerNodeGroups(bean.mainNodes ?: "", bean.ruNodes ?: "")
                        }.onFailure {
                            android.util.Log.e("BoxInstance", "registerNodeGroups: $it")
                        }
                        // Reactive MSS clamp is on by default; the profile knob
                        // is an escape hatch that also lifts an active clamp.
                        // Always applied: the detector switch is global (spans
                        // profile switches), so a default-on profile must
                        // re-enable what an opted-out profile turned off.
                        runCatching {
                            yggInstance.setMSSDetector(bean.mssClamp != false)
                        }.onFailure {
                            android.util.Log.e("BoxInstance", "setMSSDetector: $it")
                        }
                        // Cellular backup uplink: hold a cellular network request
                        // for the service lifetime so ygg can keep deprioritized
                        // standby twin links over it (SetCellularUplink in
                        // libcore). The held request keeps the modem's data
                        // session active (battery cost) — opt-in per profile.
                        if (bean.cellularBackup == true && cellularCallback == null) {
                            val request = android.net.NetworkRequest.Builder()
                                .addTransportType(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
                                .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                                .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                                .build()
                            val callback = object : android.net.ConnectivityManager.NetworkCallback() {
                                override fun onAvailable(network: android.net.Network) {
                                    SagerNet.cellularNetwork = network
                                    // Drop-then-arm: on a data-session change this
                                    // rebuilds the twins (re-resolving hostnames);
                                    // on the first callback the drop is a no-op.
                                    runCatching {
                                        yggInstance.setCellularUplink(false)
                                        yggInstance.setCellularUplink(true)
                                    }.onFailure {
                                        android.util.Log.e("BoxInstance", "cellular uplink arm: $it")
                                    }
                                }

                                override fun onLost(network: android.net.Network) {
                                    SagerNet.cellularNetwork = null
                                    runCatching { yggInstance.setCellularUplink(false) }
                                }
                            }
                            runCatching {
                                SagerNet.connectivity.requestNetwork(request, callback)
                                cellularCallback = callback
                            }.onFailure {
                                android.util.Log.e("BoxInstance", "cellular uplink request: $it")
                            }
                        }
                        // LAN ygg peer: expose an inbound peering socket so a
                        // hotspot/LAN client can peer through this node. Opt-in.
                        if (DataStore.lanYggPeer) {
                            runCatching {
                                val listenAddr =
                                    yggInstance.startLanPeerListener(LanPeerAdvertiser.PORT.toLong())
                                LanPeerAdvertiser.start(SagerNet.application, listenAddr)
                            }.onFailure {
                                android.util.Log.e("BoxInstance", "lan peer listener: $it")
                            }
                        }
                        yggdrasilInstances.add(yggInstance)
                        yggdrasilInstanceMap[profile.id] = yggInstance
                    }
                }
            }
        }

        // Publish the active Yggdrasil overlay address so the support chat UI
        // can pick the right per-address conversation. Cleared in close().
        runCatching {
            val addr = yggdrasilInstances.firstOrNull()?.address.orEmpty()
            if (addr != DataStore.activeYggAddress.orEmpty()) {
                DataStore.activeYggAddress = addr
            }
        }

        box.start()

        // After VPN is fully up (with excludeRoute for peer IPs),
        // force Yggdrasil to retry peer connections so they bypass VPN.
        for (ygg in yggdrasilInstances) {
            ygg.retryPeers()
        }

        // Start background exit-node probes (drives the 2-strike failover and
        // prefer-primary logic). Groups were registered before box.start().
        for (ygg in yggdrasilInstances) {
            ygg.startNodeProbes()
        }
    }

    @Suppress("EXPERIMENTAL_API_USAGE")
    override fun close() {
        // Release the cellular uplink request FIRST: a late NetworkCallback
        // firing into a closing ygg instance would call peer APIs on a stopped
        // core (see the ygg-close watchdog below for why that's dangerous).
        cellularCallback?.let {
            runCatching { SagerNet.connectivity.unregisterNetworkCallback(it) }
            cellularCallback = null
            SagerNet.cellularNetwork = null
        }

        // Stop the LAN peer mDNS advertisement (the Go listener itself is closed
        // by ygg.close() below).
        runCatching { LanPeerAdvertiser.stop() }
        for (ygg in yggdrasilInstances) {
            // Watchdog: ygg.close() goes into Go and has hung before (post-close
            // actor query wedged the whole service stop while the VPN kept
            // routing into a dead box). A leaked thread is far cheaper than a
            // frozen teardown — time-box the close and move on.
            val closer = Thread({ runCatching { ygg.close() } }, "ygg-close").apply {
                isDaemon = true
                start()
            }
            closer.join(8_000)
            if (closer.isAlive) {
                Logs.w("ygg.close() still stuck after 8s — abandoning it and continuing teardown")
            }
        }
        yggdrasilInstances.clear()
        yggdrasilInstanceMap.clear()

        // Clear the published Yggdrasil address — UI now sees "VPN off".
        if (!DataStore.activeYggAddress.isNullOrBlank()) {
            DataStore.activeYggAddress = ""
        }

        multicastLock?.let {
            if (it.isHeld) it.release()
            multicastLock = null
        }

        for (instance in externalInstances.values) {
            runCatching {
                instance.close()
            }
        }

        cacheFiles.removeAll { it.delete(); true }

        if (::processes.isInitialized) processes.close(GlobalScope + Dispatchers.IO)

        if (::box.isInitialized) {
            box.close()
        }
    }

}