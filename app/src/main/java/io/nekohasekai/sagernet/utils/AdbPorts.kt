package io.nekohasekai.sagernet.utils

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Detect Android's wireless-debugging port over two channels:
 *
 * 1. ``android.os.SystemProperties("service.adb.tls.port")`` — works on
 *    stock AOSP/Pixel.
 * 2. mDNS via ``NsdManager`` for ``_adb-tls-connect._tcp`` /
 *    ``_adb-tls-pairing._tcp`` — what Android Studio uses, works on every
 *    OEM that publishes the standard service descriptor (OxygenOS, MIUI, …).
 *
 * Both pair- and connect-port discovery time out after a few seconds; the
 * UI lets the user type the port by hand if discovery fails.
 */
object AdbPorts {

    fun connectPortFromProp(): Int? = readPort("service.adb.tls.port")

    fun pairPortFromProp(): Int? =
        readPort("service.adb.tls.pair.port")
            ?: readPort("service.adb.tls.pairing.port")

    /** mDNS lookup for the connect port. Returns null on timeout/error. */
    suspend fun discoverConnectPort(ctx: Context, timeoutMs: Long = 4000): Int? =
        discover(ctx, "_adb-tls-connect._tcp", timeoutMs)

    /** mDNS lookup for the transient pair port. Returns null on timeout. */
    suspend fun discoverPairPort(ctx: Context, timeoutMs: Long = 4000): Int? =
        discover(ctx, "_adb-tls-pairing._tcp", timeoutMs)

    // --- internal --------------------------------------------------------

    private fun readPort(key: String): Int? {
        val raw = readProp(key) ?: return null
        val n = raw.toIntOrNull() ?: return null
        return if (n in 1..65535) n else null
    }

    private fun readProp(key: String): String? {
        return try {
            val cls = Class.forName("android.os.SystemProperties")
            val get = cls.getMethod("get", String::class.java)
            (get.invoke(null, key) as? String)?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun discover(
        ctx: Context, serviceType: String, timeoutMs: Long,
    ): Int? = suspendCancellableCoroutine { cont ->
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsd == null) {
            cont.resume(null)
            return@suspendCancellableCoroutine
        }
        var resumed = false
        val main = Handler(Looper.getMainLooper())
        // Resolve serializes on a single Nsd connection on Android 11; queue a
        // single in-flight resolve at a time to avoid 'busy' errors.
        var resolveInFlight = false

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}
            override fun onStartDiscoveryFailed(t: String?, errorCode: Int) {
                finish(null)
            }
            override fun onStopDiscoveryFailed(t: String?, errorCode: Int) {}

            override fun onServiceFound(info: NsdServiceInfo) {
                if (resumed || resolveInFlight) return
                resolveInFlight = true
                if (Build.VERSION.SDK_INT >= 34) {
                    nsd.registerServiceInfoCallback(
                        info, ctx.mainExecutor,
                        object : NsdManager.ServiceInfoCallback {
                            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                                resolveInFlight = false
                            }
                            override fun onServiceUpdated(info: NsdServiceInfo) {
                                if (info.port > 0) finish(info.port)
                            }
                            override fun onServiceLost() {}
                            override fun onServiceInfoCallbackUnregistered() {}
                        },
                    )
                } else {
                    @Suppress("DEPRECATION")
                    nsd.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {
                            resolveInFlight = false
                        }
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            if (info.port > 0) finish(info.port)
                            else resolveInFlight = false
                        }
                    })
                }
            }
            override fun onServiceLost(info: NsdServiceInfo?) {}

            fun finish(port: Int?) {
                if (resumed) return
                resumed = true
                runCatching { nsd.stopServiceDiscovery(this) }
                cont.resume(port)
            }
        }

        try {
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Throwable) {
            cont.resume(null)
            return@suspendCancellableCoroutine
        }
        main.postDelayed({ listener.finish(null) }, timeoutMs)
        cont.invokeOnCancellation {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }
}
