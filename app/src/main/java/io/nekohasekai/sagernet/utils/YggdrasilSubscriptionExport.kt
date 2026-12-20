package io.nekohasekai.sagernet.utils

import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.yggdrasil.YggdrasilBean
import org.json.JSONArray
import org.json.JSONObject

object YggdrasilSubscriptionExport {

    data class ExportOptions(
        val includePrivateKeys: Boolean = false,
        val includeGlobalSettings: Boolean = true,
        val activeProfileOnly: Boolean = true,
    )

    fun export(options: ExportOptions): JSONObject {
        val profiles = if (options.activeProfileOnly) {
            val id = DataStore.selectedProxy
            if (id > 0) {
                listOfNotNull(SagerDatabase.proxyDao.getById(id))
            } else emptyList()
        } else {
            SagerDatabase.proxyDao.getAll()
        }.filter { it.type == ProxyEntity.TYPE_YGGDRASIL }

        val json = JSONObject()
        json.put("version", 1)
        json.put("minAppVersion", BuildConfig.VERSION_NAME.substringBefore(" "))

        if (profiles.size == 1) {
            // Single profile — flat format (directly usable as subscription)
            val bean = profiles[0].yggdrasilBean ?: return json
            exportProfileFields(json, bean, options.includePrivateKeys)
        } else if (profiles.size > 1) {
            // Multiple profiles — array format
            val arr = JSONArray()
            for (entity in profiles) {
                val bean = entity.yggdrasilBean ?: continue
                val profileJson = JSONObject()
                exportProfileFields(profileJson, bean, options.includePrivateKeys)
                arr.put(profileJson)
            }
            json.put("profiles", arr)
        }

        if (options.includeGlobalSettings) {
            json.put("global", exportGlobalSettings())
        }

        return json
    }

    private fun exportProfileFields(json: JSONObject, bean: YggdrasilBean, includePrivateKey: Boolean) {
        if (!bean.name.isNullOrBlank()) json.put("name", bean.name)
        if (includePrivateKey && !bean.privateKey.isNullOrBlank()) {
            json.put("privateKey", bean.privateKey)
        }

        // Peers as array
        if (!bean.peers.isNullOrBlank()) {
            val arr = JSONArray()
            bean.peers.split("\n").filter { it.isNotBlank() }.forEach { arr.put(it) }
            json.put("peers", arr)
        }

        // DNS as array
        if (!bean.dns.isNullOrBlank()) {
            val arr = JSONArray()
            bean.dns.split("\n").filter { it.isNotBlank() }.forEach { arr.put(it) }
            json.put("dns", arr)
        }

        // Exit-node lists: emit a "host:port" array when there are multiple
        // nodes (the failover list), otherwise the legacy single address+port
        // pair so older clients still parse it. Ingestion accepts either form.
        exportNodeList(json, bean.mainNodes, bean.serverAddress, bean.serverPort, "serverAddress", "serverPort")
        exportNodeList(json, bean.ruNodes, bean.serverAddress2, bean.serverPort2, "serverAddress2", "serverPort2")
        if (!bean.runetRules.isNullOrBlank()) {
            val arr = JSONArray()
            // runetRules may use comma, newline, or both as separators
            bean.runetRules.split("\n", ",").map { it.trim() }.filter { it.isNotBlank() }.forEach { arr.put(it) }
            json.put("runetRules", arr)
        }
        if (bean.enableMulticast != null) json.put("enableMulticast", bean.enableMulticast)
        if (bean.cellularBackup != null) json.put("cellularBackup", bean.cellularBackup)
        if (bean.mssClamp != null) json.put("mssClamp", bean.mssClamp)
        // Subscription URL list: array when there are several, else a string.
        val subList = bean.subscriptionUrl?.split("\n")?.map { it.trim() }
            ?.filter { it.isNotBlank() } ?: emptyList()
        when {
            subList.size > 1 -> {
                val arr = JSONArray()
                subList.forEach { arr.put(it) }
                json.put("subscriptionUrl", arr)
            }
            subList.size == 1 -> json.put("subscriptionUrl", subList[0])
        }
    }

    /** Emit an exit-node role as an array (>1 node) or legacy address+port. */
    private fun exportNodeList(
        json: JSONObject, nodes: String?, legacyAddr: String?, legacyPort: Int?,
        addrKey: String, portKey: String,
    ) {
        val list = nodes?.split("\n")?.map { it.trim() }?.filter { it.isNotBlank() } ?: emptyList()
        if (list.size > 1) {
            val arr = JSONArray()
            list.forEach { arr.put(it) }
            json.put(addrKey, arr)
        } else {
            if (!legacyAddr.isNullOrBlank()) json.put(addrKey, legacyAddr)
            if (legacyPort != null && legacyPort > 0) json.put(portKey, legacyPort)
        }
    }

    private fun exportGlobalSettings(): JSONObject {
        val global = JSONObject()

        // Proxy mode
        val proxyMode = when {
            !DataStore.proxyApps -> "all"
            DataStore.bypass -> "bypass"
            else -> "on"
        }
        global.put("proxyMode", proxyMode)

        // Proxy app list
        val individual = DataStore.individual
        if (individual.isNotBlank()) {
            val arr = JSONArray()
            individual.split("\n").filter { it.isNotBlank() }.forEach { arr.put(it) }
            global.put("proxyApps", arr)
        }

        // Bypass app list
        val bypass = DataStore.alwaysBypassApps
        if (bypass.isNotBlank()) {
            val arr = JSONArray()
            bypass.split("\n").filter { it.isNotBlank() }.forEach { arr.put(it) }
            global.put("bypassApps", arr)
        }

        // DNS
        val remoteDns = DataStore.remoteDns
        if (remoteDns.isNotBlank()) {
            val arr = JSONArray()
            remoteDns.split("\n").filter { it.isNotBlank() }.forEach { arr.put(it) }
            global.put("remoteDns", arr)
        }
        val directDns = DataStore.directDns
        if (directDns.isNotBlank()) {
            val arr = JSONArray()
            directDns.split("\n").filter { it.isNotBlank() }.forEach { arr.put(it) }
            global.put("directDns", arr)
        }

        global.put("enableFakeDns", DataStore.enableFakeDns)
        global.put("enableDnsRouting", DataStore.enableDnsRouting)
        global.put("enableDnsCache", DataStore.enableDnsCache)

        // Network
        global.put("trafficSniffing", DataStore.trafficSniffing)
        global.put("ipv6Mode", DataStore.ipv6Mode)
        global.put("bypassLan", DataStore.bypassLan)

        return global
    }
}
