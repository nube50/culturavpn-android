package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.*
import libcore.Libcore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Periodic dual-URL connectivity prober for non-Yggdrasil configs.
 * Pings GLOBAL and RUS URLs through the sing-box proxy and reports
 * a bitmask status: 0=none, 1=RUS only, 2=GLOBAL only, 3=both.
 */
class ConnectionProber {

    private val globalReachable = AtomicBoolean(false)
    private val rusReachable = AtomicBoolean(false)
    private val status = AtomicInteger(0)
    private var job: Job? = null

    fun start(scope: CoroutineScope, box: libcore.BoxInstance) {
        stop()
        val globalUrl = DataStore.connectionTestURL
        val rusUrl = DataStore.connectionTestURLRus
        job = scope.launch {
            while (isActive) {
                val allUp = status.get() == 3
                val interval = if (allUp) 10_000L else 1_000L

                val globalOk = async(Dispatchers.IO) {
                    try {
                        Libcore.urlTest(box, globalUrl, 5000)
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
                val rusOk = async(Dispatchers.IO) {
                    try {
                        Libcore.urlTest(box, rusUrl, 5000)
                        true
                    } catch (_: Exception) {
                        false
                    }
                }

                val g = globalOk.await()
                val r = rusOk.await()
                globalReachable.set(g)
                rusReachable.set(r)
                val newStatus = (if (g) 2 else 0) or (if (r) 1 else 0)
                val prev = status.getAndSet(newStatus)
                if (prev != newStatus) {
                    Logs.d("ConnectionProber: status changed $prev -> $newStatus (global=$g, rus=$r)")
                }

                delay(interval)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        status.set(0)
        globalReachable.set(false)
        rusReachable.set(false)
    }

    fun getProbeStatus(): Int = status.get()
}
