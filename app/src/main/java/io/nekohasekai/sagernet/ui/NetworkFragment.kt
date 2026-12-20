package io.nekohasekai.sagernet.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.aidl.SpeedDisplayData
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.databinding.LayoutNetworkBinding
import io.nekohasekai.sagernet.ktx.app

class NetworkFragment : NamedFragment(R.layout.layout_network),
    SagerConnection.Callback {

    override fun name0() = app.getString(R.string.tools_network)

    private val connection = SagerConnection(
        SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND, true
    )
    private var binding: LayoutNetworkBinding? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val b = LayoutNetworkBinding.bind(view)
        binding = b
        b.stunTest.setOnClickListener {
            startActivity(Intent(requireContext(), StunActivity::class.java))
        }
        b.traceTest.setOnClickListener {
            startActivity(Intent(requireContext(), TraceActivity::class.java))
        }

        connection.connect(requireContext(), this)
    }

    override fun onDestroyView() {
        connection.disconnect(requireContext())
        binding = null
        super.onDestroyView()
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
        val b = binding ?: return
        if (state == BaseService.State.Connected) {
            b.trafficChartCard.visibility = View.VISIBLE
        } else if (state == BaseService.State.Stopped) {
            b.trafficChartCard.visibility = View.GONE
        }
    }

    override fun onServiceConnected(service: ISagerNetService) {
        val state = try {
            BaseService.State.values()[service.state]
        } catch (_: Exception) { BaseService.State.Stopped }
        if (state == BaseService.State.Connected) {
            binding?.trafficChartCard?.visibility = View.VISIBLE
        }
    }

    // Rate over the cellular ygg uplink (rx+tx of "net:cell" peers), refreshed
    // off the main thread; cbSpeedUpdate consumes the latest snapshot. Link-
    // level bytes, so transit for mesh neighbours over our mobile data shows
    // up here too — which is exactly what a metered-data eye wants to see.
    @Volatile
    private var cellRxRate = 0L
    @Volatile
    private var cellTxRate = 0L
    private var cellPollRunning = false

    private fun pollCellRate() {
        if (cellPollRunning) return
        cellPollRunning = true
        io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher {
            try {
                val json = connection.service?.yggdrasilPeers ?: return@runOnDefaultDispatcher
                var sumRx = 0L
                var sumTx = 0L
                // Same classification as the peers screen: pinned twins are
                // always cellular; regular WAN peers (empty sintf) are cellular
                // whenever the default network itself is (wifi off). Multicast
                // LAN peers carry their iface in sintf — never counted.
                val defaultIsCell = io.nekohasekai.sagernet.SagerNet.underlyingIsCellular()
                val root = org.json.JSONObject(json)
                for (key in root.keys()) {
                    val arr = root.getJSONArray(key)
                    for (i in 0 until arr.length()) {
                        val p = arr.getJSONObject(i)
                        val sintf = p.optString("sintf")
                        val viaCell = sintf == "net:cell" || (defaultIsCell && sintf.isEmpty())
                        if (p.optBoolean("up") && viaCell) {
                            sumRx += p.optLong("rx_rate")
                            sumTx += p.optLong("tx_rate")
                        }
                    }
                }
                cellRxRate = sumRx
                cellTxRate = sumTx
            } catch (_: Exception) {
            } finally {
                cellPollRunning = false
            }
        }
    }

    // Called ~1x per second by the service with current speed data
    override fun cbSpeedUpdate(stats: SpeedDisplayData) {
        val b = binding ?: return
        b.trafficChartCard.visibility = View.VISIBLE
        b.trafficChartView.addDataPoint(
            stats.rxRateProxy + stats.rxRateDirect,
            stats.txRateProxy + stats.txRateDirect,
            cellRxRate,
            cellTxRate
        )
        pollCellRate()
    }
}
