package io.nekohasekai.sagernet.ui.profile

import android.content.Intent
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.preference.EditTextPreferenceModifiers
import io.nekohasekai.sagernet.fmt.yggdrasil.YggdrasilBean
import libcore.Libcore
import moe.matsuri.nb4a.proxy.PreferenceBinding
import moe.matsuri.nb4a.proxy.PreferenceBindingManager
import moe.matsuri.nb4a.proxy.Type

class YggdrasilSettingsActivity : ProfileSettingsActivity<YggdrasilBean>() {

    override fun createEntity() = YggdrasilBean()

    val peerEditorLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val newPeers = result.data?.getStringExtra(PeerEditorActivity.EXTRA_PEERS) ?: ""
            val oldPeers = DataStore.profileCacheStore.getString("peers") ?: ""
            if (newPeers != oldPeers) {
                DataStore.profileCacheStore.putString("peers", newPeers)
            }
            updatePeersSummary(newPeers)
        }
    }

    private fun updatePeersSummary(peersStr: String) {
        val count = peersStr.split("\n").count { it.isNotBlank() && !it.trimStart().startsWith("#") }
        val fragment = supportFragmentManager.fragments.firstOrNull()
            as? PreferenceFragmentCompat
        fragment?.findPreference<Preference>("peers")?.summary =
            if (count > 0) "$count peers" else "No peers"
    }

    private val pbm = PreferenceBindingManager()
    private val name = pbm.add(PreferenceBinding(Type.Text, "name"))
    // Exit-node failover lists: one "host:port" (or "[ipv6]:port") per line,
    // line 0 = primary. The legacy serverAddress/serverPort fields are no longer
    // edited directly — syncMirrors() realigns them with line 0 on save.
    private val mainNodes = pbm.add(PreferenceBinding(Type.Text, "mainNodes"))
    private val privateKey = pbm.add(PreferenceBinding(Type.Text, "privateKey"))
    private val peers = pbm.add(PreferenceBinding(Type.Text, "peers"))
    private val dns = pbm.add(PreferenceBinding(Type.Text, "dns"))
    private val ruNodes = pbm.add(PreferenceBinding(Type.Text, "ruNodes"))
    private val runetRules = pbm.add(PreferenceBinding(Type.Text, "runetRules"))
    private val enableMulticast = pbm.add(PreferenceBinding(Type.Bool, "enableMulticast"))
    private val cellularBackup = pbm.add(PreferenceBinding(Type.Bool, "cellularBackup"))
    private val mssClamp = pbm.add(PreferenceBinding(Type.Bool, "mssClamp"))
    private val subscriptionUrl = pbm.add(PreferenceBinding(Type.Text, "subscriptionUrl"))
    // configFeedUrl is read-only in the UI; the binding exists only so the
    // bean value round-trips through the preference cache for the summary.
    private val configFeedUrl = pbm.add(PreferenceBinding(Type.Text, "configFeedUrl"))
    private val forwardedPorts = pbm.add(PreferenceBinding(Type.Text, "forwardedPorts"))
    private val vkturnEnabled = pbm.add(PreferenceBinding(Type.Bool, "vkturnEnabled"))
    private val vkturnPeer = pbm.add(PreferenceBinding(Type.Text, "vkturnPeer"))
    private val vkturnHashes = pbm.add(PreferenceBinding(Type.Text, "vkturnHashes"))
    private val vkturnPassword = pbm.add(PreferenceBinding(Type.Text, "vkturnPassword"))
    private val vkturnWorkers = pbm.add(PreferenceBinding(Type.TextToInt, "vkturnWorkers"))
    private val vkturnHashGroup = pbm.add(PreferenceBinding(Type.Text, "vkturnHashGroup"))
    private val vkturnHashToken = pbm.add(PreferenceBinding(Type.Text, "vkturnHashToken"))
    private val olcrtcEnabled = pbm.add(PreferenceBinding(Type.Bool, "olcrtcEnabled"))
    private val olcrtcRooms = pbm.add(PreferenceBinding(Type.Text, "olcrtcRooms"))
    private val olcrtcFeedKey = pbm.add(PreferenceBinding(Type.Text, "olcrtcFeedKey"))

    override fun YggdrasilBean.init() {
        pbm.writeToCacheAll(this)
    }

    override fun YggdrasilBean.serialize() {
        pbm.fromCacheAll(this)
        // Lists are the source of truth; realign the legacy single fields.
        syncMirrors()
    }

    override fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        addPreferencesFromResource(R.xml.yggdrasil_preferences)
        pbm.setPreferenceFragment(this)

        // VK-TURN is an advanced failback transport — hide its whole category
        // from regular users; only show it once developer options are unlocked
        // (5-tap on the app version, same gate as Remote Debug).
        findPreference<androidx.preference.PreferenceCategory>("vkturnCategory")?.isVisible =
            DataStore.developerOptionsUnlocked
        findPreference<androidx.preference.PreferenceCategory>("olcrtcCategory")?.isVisible =
            DataStore.developerOptionsUnlocked

        // Peers: open dedicated editor instead of text dialog
        findPreference<Preference>("peers")?.apply {
            val currentPeers = DataStore.profileCacheStore.getString("peers") ?: ""
            val count = currentPeers.split("\n").count { it.isNotBlank() && !it.trimStart().startsWith("#") }
            summary = if (count > 0) "$count peers" else "No peers"
            setOnPreferenceClickListener {
                val intent = Intent(requireContext(), PeerEditorActivity::class.java)
                intent.putExtra(PeerEditorActivity.EXTRA_PEERS,
                    DataStore.profileCacheStore.getString("peers") ?: "")
                (requireActivity() as YggdrasilSettingsActivity).peerEditorLauncher.launch(intent)
                true
            }
        }

        // Node lists and the subscription URL list are multi-line (one entry
        // per line). Make the editors accept newlines.
        val multiLine = androidx.preference.EditTextPreference.OnBindEditTextListener {
            it.setSingleLine(false)
            it.inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        (mainNodes.preference as EditTextPreference).setOnBindEditTextListener(multiLine)
        (ruNodes.preference as EditTextPreference).setOnBindEditTextListener(multiLine)
        (subscriptionUrl.preference as EditTextPreference).setOnBindEditTextListener(multiLine)
        (privateKey.preference as EditTextPreference).summaryProvider = PasswordSummaryProvider
        (vkturnPassword.preference as EditTextPreference).summaryProvider = PasswordSummaryProvider
        (vkturnHashToken.preference as EditTextPreference).summaryProvider = PasswordSummaryProvider
        (olcrtcFeedKey.preference as EditTextPreference).summaryProvider = PasswordSummaryProvider
        (vkturnWorkers.preference as EditTextPreference)
            .setOnBindEditTextListener(EditTextPreferenceModifiers.Number)

        findPreference<Preference>("generateKey")?.setOnPreferenceClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.yggdrasil_generate_key)
                .setMessage(R.string.yggdrasil_generate_key_confirm)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    try {
                        val key = Libcore.generateYggdrasilKeyPair()
                        privateKey.preference.callChangeListener(key)
                        (privateKey.preference as EditTextPreference).text = key
                    } catch (e: Exception) {
                        MaterialAlertDialogBuilder(requireContext())
                            .setTitle("Error")
                            .setMessage(e.message)
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }
    }
}
