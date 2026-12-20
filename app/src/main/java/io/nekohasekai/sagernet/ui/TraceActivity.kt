package io.nekohasekai.sagernet.ui

import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.RemoteException
import android.util.TypedValue
import android.view.Gravity
import android.widget.TableRow
import android.widget.TextView
import androidx.core.view.isVisible
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.databinding.LayoutTraceBinding
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import libcore.Libcore
import org.json.JSONObject

class TraceActivity : ThemedActivity(), SagerConnection.Callback {

    private lateinit var binding: LayoutTraceBinding
    private val handler = Handler(Looper.getMainLooper())
    private var polling = false
    private var originalHost = ""
    private val connection = SagerConnection(SagerConnection.CONNECTION_ID_TRACE_ACTIVITY)
    private var bgService: ISagerNetService? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!polling) return
            updateResult()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = LayoutTraceBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.trace_route)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.baseline_arrow_back_24)
        }

        binding.traceStart.setOnClickListener {
            if (Libcore.isTraceRunning()) {
                stopTrace()
            } else {
                startTrace()
            }
        }

        connection.connect(this, this)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopTrace()
        connection.disconnect(this)
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {}
    override fun onServiceConnected(service: ISagerNetService) {
        bgService = service
    }

    override fun onServiceDisconnected() {
        bgService = null
    }

    private fun resolveViaService(host: String): String? {
        return try {
            bgService?.resolveHost(host)
        } catch (_: RemoteException) {
            null
        }
    }

    private fun startTrace() {
        val host = binding.traceHost.text.toString().trim()
        if (host.isEmpty()) return

        originalHost = host
        binding.traceTable.removeAllViews()
        binding.resultCard.isVisible = false
        binding.traceError.isVisible = false
        binding.traceStart.setText(R.string.trace_stop)

        runOnDefaultDispatcher {
            try {
                // Resolve via running VPN service (handles .ygg and custom DNS)
                // Skip for raw IP addresses — no resolution needed
                var resolvedHost = host
                val isIP = host.matches(Regex("^[0-9.:a-fA-F]+$")) && (host.contains('.') || host.contains(':'))
                if (!isIP && DataStore.serviceState == BaseService.State.Connected && bgService != null) {
                    val resolved = bgService?.resolveHost(host)
                    if (!resolved.isNullOrEmpty() && !resolved.startsWith("ERROR:")) {
                        resolvedHost = resolved
                    } else {
                        // AIDL resolution failed — don't fall back to system resolver
                        // (it goes through TUN and returns fakeip addresses)
                        val errorMsg = if (resolved?.startsWith("ERROR:") == true)
                            resolved.removePrefix("ERROR:")
                        else
                            "DNS resolution failed"
                        throw Exception("$host: $errorMsg")
                    }
                }

                // Get Yggdrasil SOCKS5 port for TCP ping through overlay
                val yggSocksPort = try {
                    bgService?.yggSocksPort?.toLong() ?: 0L
                } catch (_: Exception) { 0L }

                Libcore.startTrace(resolvedHost, 30, 10, "", yggSocksPort)
                onMainDispatcher {
                    polling = true
                    handler.post(pollRunnable)
                }
            } catch (e: Exception) {
                onMainDispatcher {
                    binding.traceError.text = e.message ?: "Error"
                    binding.traceError.isVisible = true
                    binding.traceStart.setText(R.string.start)
                }
            }
        }
    }

    private fun stopTrace() {
        polling = false
        handler.removeCallbacks(pollRunnable)
        Libcore.stopTrace()
        binding.traceStart.setText(R.string.start)
    }

    private fun updateResult() {
        runOnDefaultDispatcher {
            val json = Libcore.getTraceResult()
            val parsed = try {
                JSONObject(json)
            } catch (_: Exception) {
                null
            }
            val running = parsed?.optBoolean("running", false) ?: false
            onMainDispatcher {
                if (parsed != null) renderTable(parsed)
                if (!running) {
                    polling = false
                    handler.removeCallbacks(pollRunnable)
                    binding.traceStart.setText(R.string.start)
                }
            }
        }
    }

    private fun renderTable(obj: JSONObject) {
        val error = obj.optString("error", "")
        if (error.isNotEmpty()) {
            binding.traceError.text = "Error: $error"
            binding.traceError.isVisible = true
            return
        }

        val ip = obj.optString("ip", "")
        val headerText = if (originalHost.isNotEmpty() && originalHost != ip) "HOST: $originalHost ($ip)" else "HOST: $ip"
        binding.traceHeader.text = headerText
        binding.resultCard.isVisible = true

        val hops = obj.optJSONArray("hops") ?: return
        val table = binding.traceTable
        table.removeAllViews()

        // Header row
        val headerCols = arrayOf("#", "Address", "Loss%", "Snt", "Rcv", "Min", "Avg", "Max", "Last")
        table.addView(createRow(headerCols, isHeader = true))

        for (i in 0 until hops.length()) {
            val hop = hops.getJSONObject(i)
            val sent = hop.optInt("sent", 0)
            if (sent == 0) continue

            val hopNum = hop.optInt("hop", i + 1)
            val addr = hop.optString("addr", "")
            val recv = hop.optInt("recv", 0)
            val loss = hop.optDouble("loss", 0.0)
            val min = hop.optDouble("min_ms", 0.0)
            val avg = hop.optDouble("avg_ms", 0.0)
            val max = hop.optDouble("max_ms", 0.0)
            val last = hop.optDouble("last_ms", 0.0)

            val display = if (addr.isEmpty()) "*" else addr

            val cols = if (recv > 0) {
                arrayOf(
                    "$hopNum",
                    display,
                    "%.1f".format(loss),
                    "$sent",
                    "$recv",
                    "%.1f".format(min),
                    "%.1f".format(avg),
                    "%.1f".format(max),
                    "%.1f".format(last)
                )
            } else {
                arrayOf(
                    "$hopNum",
                    display,
                    "%.1f".format(loss),
                    "$sent",
                    "$recv",
                    "-",
                    "-",
                    "-",
                    "-"
                )
            }
            table.addView(createRow(cols, isHeader = false))
        }
    }

    private fun createRow(cols: Array<String>, isHeader: Boolean): TableRow {
        val row = TableRow(this)
        val dp4 = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 4f, resources.displayMetrics).toInt()
        val dp6 = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 6f, resources.displayMetrics).toInt()

        for ((index, text) in cols.withIndex()) {
            val tv = TextView(this)
            tv.text = text
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            tv.typeface = Typeface.MONOSPACE
            tv.setPadding(dp6, dp4, dp6, dp4)

            if (isHeader) {
                tv.setTypeface(tv.typeface, Typeface.BOLD)
            }

            // Right-align numeric columns (all except # and Address)
            tv.gravity = if (index >= 2) Gravity.END else Gravity.START

            row.addView(tv)
        }
        return row
    }
}
