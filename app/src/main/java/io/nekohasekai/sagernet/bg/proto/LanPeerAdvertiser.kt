package io.nekohasekai.sagernet.bg.proto

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import io.nekohasekai.sagernet.database.DataStore
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/**
 * Advertises the embedded Yggdrasil node's LAN peering listener so a hotspot/LAN
 * client (e.g. a tethered laptop) can peer with this phone.
 *
 * The Go side ([libcore.YggdrasilInstance.startLanPeerListener]) opens the actual
 * TLS peering socket; this object publishes a connect hint and registers an mDNS
 * service for discovery.
 *
 * Address strategy: the IP-based connect string (tls://<ip>:PORT) is the reliable
 * value and is what we publish to the UI. NSD/zeroconf is registered as a bonus
 * for discovery-aware clients — the stable "<name>.local" hostname is NOT
 * guaranteed resolvable on every platform, so it is not relied upon here.
 */
object LanPeerAdvertiser {
    /** Fixed TLS peering port (kept stable so the connect string is predictable). */
    const val PORT = 42424

    private const val TAG = "LanPeerAdvertiser"
    private const val SERVICE_TYPE = "_yggpeer._tcp."

    private var nsd: NsdManager? = null
    private var regListener: NsdManager.RegistrationListener? = null

    @Synchronized
    fun start(context: Context, listenAddr: String) {
        val ip = lanIpv4()
        val connect = if (ip != null) "tls://$ip:$PORT" else "tls://<phone-lan-ip>:$PORT"
        DataStore.lanYggPeerConnect = connect
        Log.i(TAG, "LAN ygg peer up ($listenAddr); add to a LAN client's ygg Peers: $connect")

        runCatching {
            val mgr = context.getSystemService(Context.NSD_SERVICE) as NsdManager
            val info = NsdServiceInfo().apply {
                serviceName = "CulturaVPN ygg"
                serviceType = SERVICE_TYPE
                port = PORT
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(s: NsdServiceInfo) {
                    Log.i(TAG, "NSD registered: ${s.serviceName} $SERVICE_TYPE")
                }

                override fun onRegistrationFailed(s: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "NSD registration failed: $errorCode")
                }

                override fun onServiceUnregistered(s: NsdServiceInfo) {}
                override fun onUnregistrationFailed(s: NsdServiceInfo, errorCode: Int) {}
            }
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            nsd = mgr
            regListener = listener
        }.onFailure { Log.w(TAG, "NSD register error: $it") }
    }

    @Synchronized
    fun stop() {
        regListener?.let { l -> runCatching { nsd?.unregisterService(l) } }
        regListener = null
        nsd = null
        if (!DataStore.lanYggPeerConnect.isNullOrBlank()) DataStore.lanYggPeerConnect = ""
    }

    /** First site-local IPv4 of an up, non-loopback interface (the hotspot/Wi-Fi). */
    private fun lanIpv4(): String? = runCatching {
        for (nif in Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!nif.isUp || nif.isLoopback) continue
            for (addr in Collections.list(nif.inetAddresses)) {
                if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                    return@runCatching addr.hostAddress
                }
            }
        }
        null
    }.getOrNull()
}
