package io.nekohasekai.sagernet.ui

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.support.SupportChatStore
import io.nekohasekai.sagernet.support.SupportMessage
import io.nekohasekai.sagernet.support.SupportSendQueue
import io.nekohasekai.sagernet.utils.AdbPorts
import io.nekohasekai.sagernet.utils.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ADB-over-Yggdrasil bootstrap UI. Two flows that work end-to-end through
 * the gVisor stack:
 *
 *  - **Always-on (root)** — preferred. Sets ``service.adb.tcp.port`` and
 *    restarts ``adbd`` so it listens on ``0.0.0.0:<port>`` regardless of
 *    Wi-Fi state. No pairing, works on cellular / hotspot / no network.
 *    Trade-off: legacy ADB-over-TCP, security relies on the Yggdrasil
 *    layer plus the device's RSA-key authorisation prompt on first
 *    connect.
 *
 *  - **Connect port** — Android wireless-debugging TLS port. We try, in
 *    order: the AOSP ``service.adb.tls.port`` system property, then mDNS
 *    discovery for ``_adb-tls-connect._tcp``, and finally let the user
 *    type the port by hand. Requires Wi-Fi on most OEMs and a one-time
 *    pair (see note below).
 *
 * Pair is *not* exposed in this UI — TLS pair through the gVisor TCP
 * proxy fails consistently for some adb client builds (the TLS handshake
 * doesn't survive the user-space stack on the way to ``localhost:<port>``,
 * while the post-pair connect handshake is forgiving enough to). For the
 * rare case where pairing is needed, the operator runs ``adb pair`` from
 * a machine on the same Wi-Fi LAN as the device once; the device then
 * stores the operator's TLS guid and Yggdrasil-only ``adb connect`` works
 * forever after. Outside developer/tester use the always-on path is the
 * recommended channel anyway.
 *
 * Forwards live as long as the VPN service runs; libcore exposes no stop
 * API today and toggling wireless debugging off severs the local listener
 * naturally so traffic just stops.
 */
class RemoteDebugFragment : ToolbarFragment(R.layout.layout_remote_debug) {

    private lateinit var persistentStatus: TextView
    private lateinit var persistentPortInput: EditText
    private lateinit var persistentToggleBtn: Button
    private lateinit var persistentCommand: TextView
    private lateinit var persistentSendBtn: Button
    private lateinit var connectStatus: TextView
    private lateinit var connectPortInput: EditText
    private lateinit var connectForwardBtn: Button
    private lateinit var connectCommand: TextView
    private lateinit var connectSendBtn: Button

    private var connectDiscoveryJob: Job? = null
    private var persistentJob: Job? = null
    private var persistentEnabled: Boolean = false
    private var lastConnectCommand: String = ""
    private var lastPersistentCommand: String = ""

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        toolbar.setTitle(R.string.menu_remote_debug)
        toolbar.setNavigationIcon(R.drawable.ic_navigation_close)
        toolbar.setNavigationOnClickListener {
            (activity as? MainActivity)?.displayFragmentWithId(R.id.nav_configuration)
        }

        // The ScrollView would otherwise let the last button slide under the
        // gesture / navigation bar — bake the inset into bottom padding so
        // every section stays scrollable into view.
        view.findViewById<View>(R.id.remote_debug_scroll)?.let { sv ->
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(sv) { v, insets ->
                val bottom = insets.getInsets(
                    androidx.core.view.WindowInsetsCompat.Type.navigationBars()
                ).bottom
                v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, bottom)
                insets
            }
        }

        persistentStatus = view.findViewById(R.id.persistent_status)
        persistentPortInput = view.findViewById(R.id.persistent_port_input)
        persistentToggleBtn = view.findViewById(R.id.persistent_toggle_btn)
        persistentCommand = view.findViewById(R.id.persistent_command)
        persistentSendBtn = view.findViewById(R.id.persistent_send_btn)
        connectStatus = view.findViewById(R.id.connect_status)
        connectPortInput = view.findViewById(R.id.connect_port_input)
        connectForwardBtn = view.findViewById(R.id.connect_forward_btn)
        connectCommand = view.findViewById(R.id.connect_command)
        connectSendBtn = view.findViewById(R.id.connect_send_btn)

        persistentToggleBtn.setOnClickListener { onPersistentToggle() }
        persistentSendBtn.setOnClickListener { sendToChat(lastPersistentCommand) }
        connectForwardBtn.setOnClickListener { onConnectForward() }
        connectSendBtn.setOnClickListener { sendToChat(lastConnectCommand) }

        // Reflect whatever ``service.adb.tcp.port`` is right now so the
        // toggle state matches reality even if the user enabled this in a
        // previous session and rebooted (props are non-persistent).
        refreshPersistentState()

        // Try to auto-fill the connect port — first the system property,
        // then mDNS. Either way the EditText stays editable so the user can
        // override or fill it in if discovery fails.
        connectStatus.setText(R.string.remote_debug_connect_searching)
        AdbPorts.connectPortFromProp()?.let {
            connectPortInput.setText(it.toString())
            connectStatus.text = getString(R.string.remote_debug_connect_on, it)
            return@let
        } ?: run {
            connectDiscoveryJob = lifecycleScope.launch {
                val port = withContext(Dispatchers.IO) {
                    AdbPorts.discoverConnectPort(requireContext())
                }
                if (port != null) {
                    connectPortInput.setText(port.toString())
                    connectStatus.text = getString(R.string.remote_debug_connect_on, port)
                } else {
                    connectStatus.setText(R.string.remote_debug_connect_unknown)
                }
            }
        }
    }

    override fun onDestroyView() {
        connectDiscoveryJob?.cancel()
        persistentJob?.cancel()
        super.onDestroyView()
    }

    private fun yggIp(): String? {
        val service = (activity as? MainActivity)?.connection?.service
        if (service != null) {
            try {
                service.yggSelfAddress?.takeIf { it.isNotBlank() }?.let { return it }
            } catch (_: Throwable) {}
        }
        return DataStore.activeYggAddress?.takeIf { !it.isNullOrBlank() }
    }

    private fun forwardPort(port: Int): Boolean {
        val service = (activity as? MainActivity)?.connection?.service ?: run {
            toast(R.string.remote_debug_vpn_off); return false
        }
        if (DataStore.serviceState != BaseService.State.Connected) {
            toast(R.string.remote_debug_vpn_off); return false
        }
        val result = try {
            service.forwardYggPort(port)
        } catch (e: Throwable) {
            "ERROR:${e.message}"
        }
        if (result != "ok") {
            Toast.makeText(requireContext(), result, Toast.LENGTH_LONG).show()
            return false
        }
        return true
    }

    private fun parsePort(text: String): Int? =
        text.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    private fun onConnectForward() {
        val port = parsePort(connectPortInput.text.toString()) ?: run {
            toast(R.string.remote_debug_port_invalid); return
        }
        if (!forwardPort(port)) return
        val ip = yggIp() ?: run { toast(R.string.remote_debug_no_ygg); return }
        lastConnectCommand = "adb connect [$ip]:$port"
        connectCommand.text = lastConnectCommand
        connectCommand.visibility = View.VISIBLE
        connectSendBtn.visibility = View.VISIBLE
    }

    // --- Always-on ADB (root) ---

    private fun readTcpPortProp(): Int {
        return try {
            val p = ProcessBuilder("getprop", "service.adb.tcp.port")
                .redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText().trim()
            p.waitFor()
            out.toIntOrNull() ?: 0
        } catch (_: Exception) { 0 }
    }

    private fun refreshPersistentState() {
        val current = readTcpPortProp()
        persistentEnabled = current in 1..65535
        if (persistentEnabled) {
            persistentPortInput.setText(current.toString())
            persistentStatus.text = getString(R.string.remote_debug_persistent_active, current)
            persistentToggleBtn.setText(R.string.remote_debug_persistent_disable)
            tryAutoForwardPersistent(current)
        } else {
            if (persistentPortInput.text.toString().isBlank()) {
                persistentPortInput.setText("5555")
            }
            persistentStatus.setText(R.string.remote_debug_persistent_inactive)
            persistentToggleBtn.setText(R.string.remote_debug_persistent_enable)
            persistentCommand.visibility = View.GONE
            persistentSendBtn.visibility = View.GONE
        }
    }

    private fun onPersistentToggle() {
        if (persistentJob?.isActive == true) return
        if (persistentEnabled) {
            disablePersistent()
        } else {
            enablePersistent()
        }
    }

    private fun enablePersistent() {
        val port = parsePort(persistentPortInput.text.toString()) ?: run {
            toast(R.string.remote_debug_port_invalid); return
        }
        persistentToggleBtn.isEnabled = false
        persistentStatus.setText(R.string.remote_debug_persistent_applying)
        persistentJob = lifecycleScope.launch {
            val (rc, out) = withContext(Dispatchers.IO) {
                if (!RootShell.isAvailable()) {
                    return@withContext Pair(-1, "no-root")
                }
                RootShell.exec(
                    "setprop service.adb.tcp.port $port && setprop ctl.restart adbd"
                )
            }
            persistentToggleBtn.isEnabled = true
            if (rc == -1 && out == "no-root") {
                persistentStatus.setText(R.string.remote_debug_root_unavailable)
                return@launch
            }
            if (rc != 0) {
                persistentStatus.text =
                    getString(R.string.remote_debug_setprop_failed, out.take(120))
                return@launch
            }
            // adbd takes ~0.5s to come back up after ctl.restart.
            delay(800)
            refreshPersistentState()
        }
    }

    private fun disablePersistent() {
        persistentToggleBtn.isEnabled = false
        persistentJob = lifecycleScope.launch {
            val (rc, out) = withContext(Dispatchers.IO) {
                if (!RootShell.isAvailable()) return@withContext Pair(-1, "no-root")
                RootShell.exec(
                    "setprop service.adb.tcp.port '' && setprop ctl.restart adbd"
                )
            }
            persistentToggleBtn.isEnabled = true
            if (rc == -1 && out == "no-root") {
                persistentStatus.setText(R.string.remote_debug_root_unavailable)
                return@launch
            }
            if (rc != 0) {
                persistentStatus.text =
                    getString(R.string.remote_debug_setprop_failed, out.take(120))
                return@launch
            }
            delay(400)
            refreshPersistentState()
        }
    }

    /** Once the prop is set we may as well wire the operator command,
     *  if the VPN is up — otherwise just show the local listener so the
     *  user knows it's live. */
    private fun tryAutoForwardPersistent(port: Int) {
        val service = (activity as? MainActivity)?.connection?.service
        if (service == null || DataStore.serviceState != BaseService.State.Connected) {
            persistentCommand.text = getString(R.string.remote_debug_persistent_local_only, port)
            persistentCommand.visibility = View.VISIBLE
            persistentSendBtn.visibility = View.GONE
            return
        }
        val result = try { service.forwardYggPort(port) } catch (e: Throwable) { "ERROR:${e.message}" }
        if (result != "ok") {
            persistentCommand.text = getString(R.string.remote_debug_persistent_local_only, port)
            persistentCommand.visibility = View.VISIBLE
            persistentSendBtn.visibility = View.GONE
            return
        }
        val ip = yggIp() ?: run {
            persistentCommand.text = getString(R.string.remote_debug_persistent_local_only, port)
            persistentCommand.visibility = View.VISIBLE
            persistentSendBtn.visibility = View.GONE
            return
        }
        lastPersistentCommand = "adb connect [$ip]:$port"
        persistentCommand.text = lastPersistentCommand
        persistentCommand.visibility = View.VISIBLE
        persistentSendBtn.visibility = View.VISIBLE
    }

    private fun sendToChat(text: String) {
        val msg = text.trim()
        if (msg.isEmpty()) return
        val supportAddr = DataStore.supportAddress.orEmpty()
        if (supportAddr.isBlank()) {
            toast(R.string.support_invalid_address); return
        }
        // Prefer the live address from the service binding — Room's
        // multi-process invalidation can lag, leaving DataStore stale in this
        // UI process even though :bg has already published the address.
        val activeAddr = yggIp().orEmpty()
        if (activeAddr.isBlank()) {
            toast(R.string.support_vpn_off); return
        }
        if (DataStore.activeYggAddress.orEmpty() != activeAddr) {
            DataStore.activeYggAddress = activeAddr
        }
        val ts = System.currentTimeMillis()
        SupportChatStore.append(activeAddr, SupportMessage(ts, fromClient = true, text = msg, sent = false))
        SupportSendQueue.ensureRunning()
        Toast.makeText(requireContext(), R.string.remote_debug_sent, Toast.LENGTH_SHORT).show()
    }

    private fun toast(resId: Int) {
        Toast.makeText(requireContext(), resId, Toast.LENGTH_SHORT).show()
    }
}
