package io.nekohasekai.sagernet.ui

import android.os.Build
import android.os.Bundle
import android.text.format.DateFormat
import android.view.Gravity
import androidx.core.content.ContextCompat
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.support.SupportChatStore
import io.nekohasekai.sagernet.support.SupportMessage
import io.nekohasekai.sagernet.support.SupportSendQueue
import io.nekohasekai.sagernet.support.SupportTicketSender
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class SupportRequestFragment : ToolbarFragment(R.layout.layout_support_request) {

    private lateinit var noYggPane: LinearLayout
    private lateinit var emptyPane: LinearLayout
    private lateinit var chatPane: LinearLayout

    /** Address whose chat is currently displayed; empty until first load. */
    private var currentAddress: String = ""

    // Empty (first ticket) form
    private lateinit var descriptionInput: EditText
    private lateinit var submitButton: Button
    private lateinit var progress: ProgressBar

    // Chat form
    private lateinit var messagesView: RecyclerView
    private lateinit var chatInputRow: LinearLayout
    private lateinit var chatInput: EditText
    private lateinit var chatSend: ImageButton
    private lateinit var chatClosedRow: LinearLayout
    private lateinit var chatReopenButton: Button

    private val messages = ArrayList<SupportMessage>()
    private val adapter = MessagesAdapter()

    /** Per-address closed flag, persisted in DataStore via dynamic key. */
    private fun closedKey(address: String): String =
        "supportTicketClosed_" + SupportChatStore.run {
            address.replace(":", "_").filter { it.isLetterOrDigit() || it == '_' }
        }

    private fun isCurrentClosed(): Boolean {
        if (currentAddress.isBlank()) return false
        return DataStore.configurationStore.getBoolean(closedKey(currentAddress)) == true
    }

    private fun setCurrentClosed(closed: Boolean) {
        if (currentAddress.isBlank()) return
        DataStore.configurationStore.putBoolean(closedKey(currentAddress), closed)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        toolbar.setTitle(R.string.menu_support)

        noYggPane = view.findViewById(R.id.support_no_ygg_pane)
        emptyPane = view.findViewById(R.id.support_empty_pane)
        chatPane = view.findViewById(R.id.support_chat_pane)

        descriptionInput = view.findViewById(R.id.support_description)
        submitButton = view.findViewById(R.id.support_submit)
        progress = view.findViewById(R.id.support_progress)
        submitButton.setOnClickListener { onTicketSubmit() }

        messagesView = view.findViewById(R.id.support_messages)
        chatInputRow = view.findViewById(R.id.support_chat_input_row)
        chatInput = view.findViewById(R.id.support_chat_input)
        chatSend = view.findViewById(R.id.support_chat_send)
        chatSend.setOnClickListener { onChatSend() }

        chatClosedRow = view.findViewById(R.id.support_chat_closed_row)
        chatReopenButton = view.findViewById(R.id.support_chat_reopen)
        chatReopenButton.setOnClickListener { onReopen() }

        toolbar.inflateMenu(R.menu.support_chat_menu)
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_support_clear -> { confirmClearChat(); true }
                R.id.action_support_close -> { confirmCloseTicket(); true }
                else -> false
            }
        }

        messagesView.layoutManager = LinearLayoutManager(requireContext()).apply { stackFromEnd = true }
        messagesView.adapter = adapter

        // Keep the input row / submit button above the system navigation bar on
        // Android 15+ edge-to-edge.
        if (Build.VERSION.SDK_INT >= 35) {
            ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
                val bottom = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
                ).bottom
                chatPane.updatePadding(bottom = bottom)
                emptyPane.updatePadding(bottom = bottom)
                noYggPane.updatePadding(bottom = bottom)
                insets
            }
        }

        // Initial load for the address that's active right now.
        loadForAddress(DataStore.activeYggAddress.orEmpty())

        // Update the ✓ on a bubble as soon as the queue acks delivery.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                SupportSendQueue.sent.collect { ts ->
                    val idx = messages.indexOfFirst { it.ts == ts }
                    if (idx >= 0 && !messages[idx].sent) {
                        messages[idx] = messages[idx].copy(sent = true)
                        adapter.notifyItemChanged(idx)
                    }
                }
            }
        }

        // Watch the active address — switch chat history when the user
        // changes profile, restarts the VPN, or stops it.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                addressWatcher()
            }
        }

        // Background poll while visible.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                pollLoop()
            }
        }
    }

    private fun loadForAddress(address: String) {
        currentAddress = address
        messages.clear()
        if (address.isNotBlank()) {
            messages.addAll(SupportChatStore.load(address))
        }
        adapter.notifyDataSetChanged()
        renderPane()
        scrollToBottom()
        // Resume queue if there are leftover unsent messages.
        if (address.isNotBlank() && messages.any { it.fromClient && !it.sent }) {
            SupportSendQueue.ensureRunning()
        }
    }

    private suspend fun addressWatcher() {
        while (true) {
            val live = DataStore.activeYggAddress.orEmpty()
            if (live != currentAddress) {
                loadForAddress(live)
            }
            delay(2_000)
        }
    }

    private fun renderPane() {
        val noYgg = currentAddress.isBlank()
        if (noYgg) {
            noYggPane.visibility = View.VISIBLE
            emptyPane.visibility = View.GONE
            chatPane.visibility = View.GONE
            updateMenuVisibility(false)
            return
        }
        noYggPane.visibility = View.GONE
        val hasHistory = messages.isNotEmpty()
        emptyPane.visibility = if (hasHistory) View.GONE else View.VISIBLE
        chatPane.visibility = if (hasHistory) View.VISIBLE else View.GONE
        // Menu only relevant once a chat thread exists.
        updateMenuVisibility(hasHistory)
        // Closed-state input swap.
        if (hasHistory) {
            val closed = isCurrentClosed()
            chatInputRow.visibility = if (closed) View.GONE else View.VISIBLE
            chatClosedRow.visibility = if (closed) View.VISIBLE else View.GONE
        }
    }

    private fun updateMenuVisibility(visible: Boolean) {
        toolbar.menu.findItem(R.id.action_support_clear)?.isVisible = visible
        toolbar.menu.findItem(R.id.action_support_close)?.isVisible = visible && !isCurrentClosed()
    }

    // --- 3-dot menu actions ---

    private fun confirmClearChat() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.support_clear_confirm_title)
            .setMessage(R.string.support_clear_confirm_msg)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> doClearChat() }
            .show()
    }

    private fun doClearChat() {
        if (currentAddress.isBlank()) return
        // Fire-and-forget marker so the operator sees that the user wiped the
        // thread on their side. We don't queue it (the queue reads from the
        // store we're about to wipe) — best-effort one-shot via the API.
        val supportAddr = DataStore.supportAddress.orEmpty()
        if (supportAddr.isNotBlank()) {
            val text = getString(R.string.support_cleared_marker)
            viewLifecycleOwner.lifecycleScope.launch {
                runCatching { SupportTicketSender.sendChatMessage(supportAddr, text) }
            }
        }
        SupportChatStore.clear(currentAddress)
        messages.clear()
        adapter.notifyDataSetChanged()
        setCurrentClosed(false)
        renderPane()
    }

    private fun confirmCloseTicket() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.support_close_confirm_title)
            .setMessage(R.string.support_close_confirm_msg)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> doCloseTicket() }
            .show()
    }

    private fun doCloseTicket() {
        val supportAddr = DataStore.supportAddress.orEmpty()
        if (supportAddr.isNotBlank()) {
            val text = getString(R.string.support_closed_marker)
            viewLifecycleOwner.lifecycleScope.launch {
                runCatching { SupportTicketSender.sendChatMessage(supportAddr, text) }
            }
        }
        setCurrentClosed(true)
        DataStore.supportAccessEnabled = false
        renderPane()
    }

    private fun onReopen() {
        setCurrentClosed(false)
        DataStore.supportAccessEnabled = true
        renderPane()
    }

    private fun scrollToBottom() {
        if (messages.isNotEmpty()) {
            messagesView.post {
                if (isAdded) messagesView.scrollToPosition(messages.size - 1)
            }
        }
    }

    // First-time ticket submit (with log attachment)
    private fun onTicketSubmit() {
        val description = descriptionInput.text.toString().trim()
        if (description.isEmpty()) {
            Toast.makeText(requireContext(), R.string.support_request_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val address = DataStore.supportAddress.orEmpty()
        if (address.isBlank()) {
            Toast.makeText(requireContext(), R.string.support_invalid_address, Toast.LENGTH_LONG).show()
            return
        }
        if (DataStore.serviceState != BaseService.State.Connected) {
            showVpnOffDialog()
            return
        }
        if (currentAddress.isBlank()) {
            renderPane()
            return
        }

        setBusy(true)
        viewLifecycleOwner.lifecycleScope.launch {
            val result = SupportTicketSender.send(address, description)
            setBusy(false)
            if (result.isSuccess) {
                DataStore.supportAccessEnabled = true
                // Append the description locally as a client message so the chat
                // UI shows the same thread that the server stored.
                appendLocal(SupportMessage(System.currentTimeMillis(), fromClient = true, text = description))
                descriptionInput.text.clear()
                renderPane()
                scrollToBottom()
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.menu_support)
                    .setMessage(R.string.support_request_sent)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            } else {
                val msg = result.exceptionOrNull()?.message ?: "unknown"
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.menu_support)
                    .setMessage(getString(R.string.support_request_failed, msg))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    // Subsequent chat send (no log attachment). Hands off to SupportSendQueue
    // which retries forever every 10 seconds; a ⏳ ↦ ✓ status flip on the
    // bubble shows the user when delivery actually completed.
    private fun onChatSend() {
        val text = chatInput.text.toString().trim()
        if (text.isEmpty()) return
        if (DataStore.supportAddress.isNullOrBlank()) {
            Toast.makeText(requireContext(), R.string.support_invalid_address, Toast.LENGTH_LONG).show()
            return
        }
        if (currentAddress.isBlank()) return

        val sentTs = System.currentTimeMillis()
        val local = SupportMessage(sentTs, fromClient = true, text = text, sent = false)
        appendLocal(local)
        chatInput.text.clear()
        scrollToBottom()
        SupportSendQueue.ensureRunning()
    }

    private suspend fun pollLoop() {
        while (true) {
            val supportAddr = DataStore.supportAddress.orEmpty()
            if (supportAddr.isNotBlank() &&
                DataStore.serviceState == BaseService.State.Connected &&
                currentAddress.isNotBlank() &&
                messages.isNotEmpty() // don't poll empty threads
            ) {
                val since = SupportChatStore.maxTs(currentAddress)
                val result = SupportTicketSender.poll(supportAddr, since)
                result.getOrNull()?.let { serverMessages ->
                    handlePolled(since, serverMessages)
                }
            }
            delay(15_000)
        }
    }

    /** Merge server messages into local store, avoiding duplicates of our own sent msgs. */
    private fun handlePolled(since: Long, serverMessages: List<SupportMessage>) {
        if (serverMessages.isEmpty()) return
        val known = messages.map { it.ts to it.text }.toHashSet()
        var added = 0
        for (sm in serverMessages) {
            if (sm.ts <= since) continue
            // Client echoes of our own messages arrive with slightly different ts
            // than the optimistic local copy; dedup only exact matches.
            if ((sm.ts to sm.text) in known) continue
            if (!sm.fromClient) {
                // Operator replies are authoritative.
                appendLocal(sm)
                added++
            } else {
                // Our own client message re-echoed — skip if already appended locally.
                val hasSameText = messages.any { it.fromClient && it.text == sm.text }
                if (!hasSameText) {
                    appendLocal(sm)
                    added++
                }
            }
        }
        if (added > 0) scrollToBottom()
    }

    private fun appendLocal(m: SupportMessage) {
        if (currentAddress.isBlank()) return
        messages.add(m)
        adapter.notifyItemInserted(messages.size - 1)
        SupportChatStore.append(currentAddress, m)
    }

    private fun setBusy(busy: Boolean) {
        submitButton.isEnabled = !busy
        descriptionInput.isEnabled = !busy
        submitButton.text = if (busy) "" else getString(R.string.support_request_submit)
        progress.visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun showVpnOffDialog() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.menu_support)
            .setMessage(R.string.support_vpn_off)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    // --- RecyclerView adapter ---------------------------------------------

    private inner class MessagesAdapter : RecyclerView.Adapter<MessagesAdapter.VH>() {

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val bubble: LinearLayout = v.findViewById(R.id.support_msg_bubble)
            val text: TextView = v.findViewById(R.id.support_msg_text)
            val time: TextView = v.findViewById(R.id.support_msg_time)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.layout_support_message, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = messages.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val m = messages[position]
            val ctx = holder.itemView.context
            holder.text.text = m.text

            val timeText = DateFormat.getTimeFormat(ctx).format(m.ts)
            // Append a tiny status mark to client bubbles: an ellipsis while
            // the queue is still retrying, then a check once the server acks.
            // Operator bubbles stay plain.
            holder.time.text = if (m.fromClient) {
                if (m.sent) "$timeText  \u2713" else "$timeText  \u2026"
            } else {
                timeText
            }

            val lp = holder.bubble.layoutParams as FrameLayout.LayoutParams
            lp.gravity = if (m.fromClient) Gravity.END else Gravity.START
            holder.bubble.layoutParams = lp

            val bubbleRes = if (m.fromClient) R.drawable.bubble_client else R.drawable.bubble_operator
            holder.bubble.setBackgroundResource(bubbleRes)

            val textColor = if (m.fromClient) R.color.support_bubble_client_text
            else R.color.support_bubble_operator_text
            val color = ContextCompat.getColor(ctx, textColor)
            holder.text.setTextColor(color)
            holder.time.setTextColor(color)
        }
    }
}
