package io.nekohasekai.sagernet.ui.profile

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.widget.ScrollView
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ui.ThemedActivity
import kotlinx.coroutines.*
import java.net.InetAddress

class PeerEditorActivity : ThemedActivity() {

    companion object {
        const val EXTRA_PEERS = "peers"
        private const val TYPE_PEER = 0
        private const val TYPE_ADD = 1
    }

    // All lines (peers + comments), preserving order
    private val allLines = mutableListOf<String>()
    // Indices into allLines for non-comment peers only
    private val displayIndices = mutableListOf<Int>()

    private lateinit var adapter: PeerAdapter
    private lateinit var touchHelper: ItemTouchHelper
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val geoCache = mutableMapOf<String, String>()

    private fun isComment(line: String) = line.trimStart().startsWith("#")

    private fun rebuildDisplayIndices() {
        displayIndices.clear()
        allLines.forEachIndexed { i, line ->
            if (!isComment(line)) displayIndices.add(i)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.layout_peer_editor)

        val toolbar = findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar)
        toolbar.setNavigationOnClickListener { saveAndFinish() }

        val peersStr = intent.getStringExtra(EXTRA_PEERS) ?: ""
        allLines.addAll(peersStr.split("\n").filter { it.isNotBlank() })
        rebuildDisplayIndices()

        adapter = PeerAdapter()
        val rv = findViewById<RecyclerView>(R.id.peers_list)
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter

        // Drag-and-drop (only for peer items, not the Add button)
        touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        ) {
            override fun getDragDirs(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                if (viewHolder is AddButtonViewHolder) return 0
                return super.getDragDirs(recyclerView, viewHolder)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                if (target is AddButtonViewHolder) return false
                val fromDisplay = viewHolder.bindingAdapterPosition
                val toDisplay = target.bindingAdapterPosition
                if (fromDisplay >= displayIndices.size || toDisplay >= displayIndices.size) return false

                val fromData = displayIndices[fromDisplay]
                val toData = displayIndices[toDisplay]
                val item = allLines.removeAt(fromData)
                allLines.add(toData, item)
                rebuildDisplayIndices()
                adapter.notifyItemMoved(fromDisplay, toDisplay)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
        })
        touchHelper.attachToRecyclerView(rv)

        resolveAllFlags()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    @Deprecated("Use OnBackPressedCallback")
    override fun onBackPressed() {
        saveAndFinish()
    }

    private fun saveAndFinish() {
        val result = Intent().putExtra(EXTRA_PEERS, allLines.joinToString("\n"))
        setResult(Activity.RESULT_OK, result)
        finish()
    }

    private fun showRawEditDialog() {
        val editText = EditText(this).apply {
            setText(allLines.joinToString("\n"))
            setHintTextColor(0x80FFFFFF.toInt())
            setPadding(48, 32, 48, 16)
            isSingleLine = false
            minLines = 10
            setHorizontallyScrolling(false)
            textSize = 12f
        }
        val scrollView = ScrollView(this).apply {
            addView(editText)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.yggdrasil_peers)
            .setView(scrollView)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val input = editText.text.toString()
                allLines.clear()
                allLines.addAll(input.split("\n").filter { it.isNotBlank() })
                rebuildDisplayIndices()
                adapter.notifyDataSetChanged()
                resolveAllFlags()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAddDialog() {
        val editText = EditText(this).apply {
            hint = "tls://host:port?sni=example.com"
            setHintTextColor(0x80FFFFFF.toInt())
            setPadding(48, 32, 48, 16)
            isSingleLine = false
            minLines = 2
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.yggdrasil_add_peer)
            .setView(editText)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val input = editText.text.toString().trim()
                if (input.isNotEmpty()) {
                    val newPeers = input.split("\n").filter { it.isNotBlank() }
                    allLines.addAll(newPeers)
                    rebuildDisplayIndices()
                    adapter.notifyDataSetChanged()
                    resolveFlags(newPeers)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showEditDialog(displayPos: Int) {
        val dataIdx = displayIndices[displayPos]
        val editText = EditText(this).apply {
            setText(allLines[dataIdx])
            hint = "tls://host:port?sni=example.com"
            setHintTextColor(0x80FFFFFF.toInt())
            setPadding(48, 32, 48, 16)
            isSingleLine = false
            minLines = 2
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.yggdrasil_edit_peer)
            .setView(editText)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val input = editText.text.toString().trim()
                if (input.isNotEmpty()) {
                    allLines[dataIdx] = input
                    rebuildDisplayIndices()
                    adapter.notifyItemChanged(displayPos)
                    resolveFlags(listOf(input))
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ── URI Parsing ──

    private fun extractHost(peerUri: String): String? {
        return try {
            val uri = Uri.parse(peerUri)
            uri.host
        } catch (_: Exception) {
            null
        }
    }

    private fun extractPriority(peerUri: String): Int? {
        return try {
            val uri = Uri.parse(peerUri)
            uri.getQueryParameter("priority")?.toIntOrNull()
        } catch (_: Exception) {
            null
        }
    }

    // ── Country Flags ──

    private fun countryCodeToFlag(code: String): String {
        if (code.length != 2) return "\uD83C\uDF10"
        return code.uppercase().map { char ->
            String(Character.toChars(0x1F1E6 - 'A'.code + char.code))
        }.joinToString("")
    }

    private fun resolveAllFlags() {
        val peers = displayIndices.map { allLines[it] }
        resolveFlags(peers)
    }

    private fun resolveFlags(peers: List<String>) {
        val hosts = peers.filter { !isComment(it) }
            .mapNotNull { extractHost(it) }.distinct()
            .filter { it !in geoCache }
        if (hosts.isEmpty()) return

        scope.launch {
            val results = withContext(Dispatchers.IO) {
                hosts.associateWith { host ->
                    try {
                        val ip = try {
                            InetAddress.getByName(host).hostAddress ?: host
                        } catch (_: Exception) {
                            host
                        }
                        val cls = Class.forName("libcore.Libcore")
                        val method = cls.getMethod("queryGeoIP", String::class.java)
                        (method.invoke(null, ip) as? String) ?: ""
                    } catch (_: Exception) {
                        ""
                    }
                }
            }
            geoCache.putAll(results)
            adapter.notifyDataSetChanged()
        }
    }

    // ── Adapter with two view types ──

    inner class PeerAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemViewType(position: Int) =
            if (position < displayIndices.size) TYPE_PEER else TYPE_ADD

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == TYPE_PEER) {
                PeerViewHolder(inflater.inflate(R.layout.layout_peer_editor_item, parent, false))
            } else {
                AddButtonViewHolder(inflater.inflate(R.layout.layout_peer_editor_add, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder is PeerViewHolder) {
                val dataIdx = displayIndices[position]
                holder.bind(allLines[dataIdx], position)
            }
        }

        // peers + 1 for Add button
        override fun getItemCount() = displayIndices.size + 1
    }

    @SuppressLint("ClickableViewAccessibility")
    inner class PeerViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val dragHandle: ImageView = view.findViewById(R.id.drag_handle)
        private val flag: TextView = view.findViewById(R.id.peer_flag)
        private val priority: TextView = view.findViewById(R.id.peer_priority)
        private val uri: TextView = view.findViewById(R.id.peer_uri)
        private val btnEdit: ImageButton = view.findViewById(R.id.btn_edit)
        private val btnCopy: ImageButton = view.findViewById(R.id.btn_copy)
        private val btnDelete: ImageButton = view.findViewById(R.id.btn_delete)

        init {
            dragHandle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    touchHelper.startDrag(this)
                }
                false
            }
        }

        fun bind(peer: String, displayPos: Int) {
            uri.text = peer

            val host = extractHost(peer)
            val cc = if (host != null) geoCache[host] else null
            flag.text = if (!cc.isNullOrEmpty()) countryCodeToFlag(cc) else "\uD83C\uDF10"

            val pri = extractPriority(peer)
            if (pri != null) {
                priority.visibility = View.VISIBLE
                priority.text = "Pri:$pri"
            } else {
                priority.visibility = View.GONE
            }

            btnEdit.setOnClickListener {
                showEditDialog(bindingAdapterPosition)
            }

            btnCopy.setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("peer", peer))
                Toast.makeText(this@PeerEditorActivity, "Copied", Toast.LENGTH_SHORT).show()
            }

            btnDelete.setOnClickListener {
                val pos = bindingAdapterPosition
                MaterialAlertDialogBuilder(this@PeerEditorActivity)
                    .setTitle(R.string.yggdrasil_delete_peer)
                    .setMessage(peer)
                    .setPositiveButton(R.string.yes) { _, _ ->
                        val dataIdx = displayIndices[pos]
                        allLines.removeAt(dataIdx)
                        rebuildDisplayIndices()
                        adapter.notifyItemRemoved(pos)
                        adapter.notifyItemRangeChanged(pos, displayIndices.size - pos + 1)
                    }
                    .setNegativeButton(R.string.no, null)
                    .show()
            }
        }
    }

    inner class AddButtonViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        init {
            view.findViewById<MaterialButton>(R.id.btn_add_peer).setOnClickListener {
                showAddDialog()
            }
            view.findViewById<ImageButton>(R.id.btn_raw_edit).setOnClickListener {
                showRawEditDialog()
            }
        }
    }
}
