package io.nekohasekai.sagernet.fmt.yggdrasil

import io.nekohasekai.sagernet.ktx.linkBuilder
import io.nekohasekai.sagernet.ktx.toLink
import io.nekohasekai.sagernet.ktx.urlSafe
import libcore.Libcore
import moe.matsuri.nb4a.SingBoxOptions
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Link format: yggdrasil://serverAddress:serverPort?peers=peer1,peer2&dns=addr#name
// Private key is never shared; a new key is generated on import if absent.
// Legacy links with privateKey@... are still accepted.

fun parseYggdrasil(url: String): YggdrasilBean {
    val link = url.replace("yggdrasil://", "https://").toHttpUrlOrNull()
        ?: error("invalid yggdrasil link $url")
    return YggdrasilBean().apply {
        privateKey = link.username.takeIf { it.isNotBlank() } ?: Libcore.generateYggdrasilKeyPair()
        serverAddress = link.host
        serverPort = link.port
        name = link.fragment
        link.queryParameter("peers")?.let {
            peers = it.split(",").filter { p -> p.isNotBlank() }.joinToString("\n")
        }
        link.queryParameter("dns")?.let { dns = it }
        link.queryParameter("server2")?.let { serverAddress2 = it }
        link.queryParameter("port2")?.let { serverPort2 = it.toIntOrNull() ?: 1080 }
        link.queryParameter("runet_rules")?.let {
            runetRules = it.split(",").filter { r -> r.isNotBlank() }.joinToString("\n")
        }
        link.queryParameter("sub")?.let { subscriptionUrl = it }
        link.queryParameter("cellular")?.let { cellularBackup = it == "1" || it.equals("true", true) }
        link.queryParameter("mssclamp")?.let { mssClamp = it == "1" || it.equals("true", true) }
        link.queryParameter("vkturn")?.let { vkturnEnabled = it == "1" || it.equals("true", true) }
        link.queryParameter("vkturn_peer")?.let { vkturnPeer = it }
        link.queryParameter("vkturn_hashes")?.let { vkturnHashes = it }
        link.queryParameter("vkturn_pass")?.let { vkturnPassword = it }
        link.queryParameter("vkturn_workers")?.let { vkturnWorkers = it.toIntOrNull() ?: 9 }
        link.queryParameter("vkturn_hash_group")?.let { vkturnHashGroup = it }
        link.queryParameter("vkturn_hash_token")?.let { vkturnHashToken = it }
        link.queryParameter("olcrtc")?.let { olcrtcEnabled = it == "1" || it.equals("true", true) }
        link.queryParameter("olcrtc_rooms")?.let { olcrtcRooms = it }
        link.queryParameter("olcrtc_key")?.let { olcrtcFeedKey = it }
    }
}

fun YggdrasilBean.toUri(): String {
    val builder = linkBuilder()
        .host(serverAddress)
        .port(serverPort)
    if (peers.isNotBlank()) {
        val peerList = peers.split("\n").filter { it.isNotBlank() }.joinToString(",")
        builder.addQueryParameter("peers", peerList)
    }
    if (dns.isNotBlank()) builder.addQueryParameter("dns", dns)
    if (serverAddress2.isNotBlank()) {
        builder.addQueryParameter("server2", serverAddress2)
        builder.addQueryParameter("port2", serverPort2.toString())
    }
    if (runetRules.isNotBlank()) {
        val rulesList = runetRules.split("\n").filter { it.isNotBlank() }.joinToString(",")
        builder.addQueryParameter("runet_rules", rulesList)
    }
    if (subscriptionUrl.isNotBlank()) builder.addQueryParameter("sub", subscriptionUrl)
    if (cellularBackup == true) builder.addQueryParameter("cellular", "1")
    if (mssClamp == false) builder.addQueryParameter("mssclamp", "0")
    if (vkturnEnabled == true) {
        builder.addQueryParameter("vkturn", "1")
        if (vkturnPeer.isNotBlank()) builder.addQueryParameter("vkturn_peer", vkturnPeer)
        if (vkturnHashes.isNotBlank()) builder.addQueryParameter("vkturn_hashes", vkturnHashes)
        if (vkturnPassword.isNotBlank()) builder.addQueryParameter("vkturn_pass", vkturnPassword)
        builder.addQueryParameter("vkturn_workers", (vkturnWorkers ?: 9).toString())
        if (vkturnHashGroup.isNotBlank()) builder.addQueryParameter("vkturn_hash_group", vkturnHashGroup)
        if (vkturnHashToken.isNotBlank()) builder.addQueryParameter("vkturn_hash_token", vkturnHashToken)
    }
    if (olcrtcEnabled == true) {
        builder.addQueryParameter("olcrtc", "1")
        if (olcrtcRooms.isNotBlank()) builder.addQueryParameter("olcrtc_rooms", olcrtcRooms)
        if (olcrtcFeedKey.isNotBlank()) builder.addQueryParameter("olcrtc_key", olcrtcFeedKey)
    }
    if (name.isNotBlank()) builder.encodedFragment(name.urlSafe())
    return builder.toLink("yggdrasil")
}

fun buildSingBoxOutboundYggdrasilBean(bean: YggdrasilBean, socksPort: Int): SingBoxOptions.Outbound_SocksOptions {
    return SingBoxOptions.Outbound_SocksOptions().apply {
        type = "socks"
        server = "127.0.0.1"
        server_port = socksPort
    }
}
