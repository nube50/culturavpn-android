package io.nekohasekai.sagernet.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.activity.OnBackPressedCallback
import androidx.activity.addCallback
import androidx.core.app.ActivityCompat
import androidx.preference.*
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.preference.EditTextPreferenceModifiers
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.utils.Theme
import moe.matsuri.nb4a.ui.*

class SettingsPreferenceFragment : PreferenceFragmentCompat() {

    private lateinit var isProxyApps: SwitchPreference

    private lateinit var globalCustomConfig: EditConfigPreference

    // The full preference tree is inflated once (so every findPreference binding
    // below keeps working); the "Advanced settings" entry is a nested
    // PreferenceScreen we swap to in-place. rootScreen is the top screen we
    // return to on back.
    private var rootScreen: PreferenceScreen? = null
    private var subScreenBack: OnBackPressedCallback? = null


    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        listView.layoutManager = FixedLinearLayoutManager(listView)
    }

    private val reloadListener = Preference.OnPreferenceChangeListener { _, _ ->
        needReload()
        true
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.preferenceDataStore = DataStore.configurationStore
        DataStore.initGlobal()
        addPreferencesFromResource(R.xml.global_preferences)
        rootScreen = preferenceScreen

        val appTheme = findPreference<ColorPickerPreference>(Key.APP_THEME)!!
        appTheme.setOnPreferenceChangeListener { _, newTheme ->
            if (DataStore.serviceState.started) {
                SagerNet.reloadService()
            }
            val theme = Theme.getTheme(newTheme as Int)
            app.setTheme(theme)
            requireActivity().apply {
                setTheme(theme)
                ActivityCompat.recreate(this)
            }
            true
        }

        val nightTheme = findPreference<SimpleMenuPreference>(Key.NIGHT_THEME)!!
        nightTheme.setOnPreferenceChangeListener { _, newTheme ->
            Theme.currentNightMode = (newTheme as String).toInt()
            Theme.applyNightTheme()
            true
        }
        val mixedPort = findPreference<EditTextPreference>(Key.MIXED_PORT)!!
        val serviceMode = findPreference<Preference>(Key.SERVICE_MODE)!!
        val allowAccess = findPreference<Preference>(Key.ALLOW_ACCESS)!!
        val appendHttpProxy = findPreference<SwitchPreference>(Key.APPEND_HTTP_PROXY)!!

        // LAN ygg peer: when the listener is up, show the connect string (which a
        // LAN client pastes into its ygg Peers) as the toggle's summary.
        findPreference<SwitchPreference>(Key.LAN_YGG_PEER)?.let { pref ->
            DataStore.lanYggPeerConnect?.takeIf { it.isNotBlank() }?.let { pref.summary = it }
        }

        val showDirectSpeed = findPreference<SwitchPreference>(Key.SHOW_DIRECT_SPEED)!!
        val ipv6Mode = findPreference<Preference>(Key.IPV6_MODE)!!
        val trafficSniffing = findPreference<Preference>(Key.TRAFFIC_SNIFFING)!!

        val bypassLan = findPreference<SwitchPreference>(Key.BYPASS_LAN)!!
        val bypassLanInCore = findPreference<SwitchPreference>(Key.BYPASS_LAN_IN_CORE)!!

        val remoteDns = findPreference<EditTextPreference>(Key.REMOTE_DNS)!!
        val directDns = findPreference<EditTextPreference>(Key.DIRECT_DNS)!!
        val enableDnsRouting = findPreference<SwitchPreference>(Key.ENABLE_DNS_ROUTING)!!
        val enableFakeDns = findPreference<SwitchPreference>(Key.ENABLE_FAKEDNS)!!

        val logLevel = findPreference<LongClickListPreference>(Key.LOG_LEVEL)!!
        val mtu = findPreference<MTUPreference>(Key.MTU)!!
        globalCustomConfig = findPreference(Key.GLOBAL_CUSTOM_CONFIG)!!
        globalCustomConfig.useConfigStore(Key.GLOBAL_CUSTOM_CONFIG)

        logLevel.dialogLayoutResource = R.layout.layout_loglevel_help
        logLevel.setOnPreferenceChangeListener { _, _ ->
            needRestart()
            true
        }
        logLevel.setOnLongClickListener {
            if (context == null) return@setOnLongClickListener true

            val view = EditText(context).apply {
                inputType = EditorInfo.TYPE_CLASS_NUMBER
                var size = DataStore.logBufSize
                if (size == 0) size = 50
                setText(size.toString())
            }

            MaterialAlertDialogBuilder(requireContext()).setTitle("Log buffer size (kb)")
                .setView(view)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    DataStore.logBufSize = view.text.toString().toInt()
                    if (DataStore.logBufSize <= 0) DataStore.logBufSize = 50
                    needRestart()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }

        mixedPort.setOnBindEditTextListener(EditTextPreferenceModifiers.Port)

        val metedNetwork = findPreference<Preference>(Key.METERED_NETWORK)!!
        if (Build.VERSION.SDK_INT < 28) {
            metedNetwork.remove()
        }
        isProxyApps = findPreference(Key.PROXY_APPS)!!
        isProxyApps.setOnPreferenceChangeListener { _, newValue ->
            startActivity(Intent(activity, AppManagerActivity::class.java))
            if (newValue as Boolean) DataStore.dirty = true
            newValue
        }

        findPreference<Preference>(Key.ALWAYS_BYPASS_APPS)?.apply {
            val count = DataStore.alwaysBypassApps.split('\n').count { it.isNotBlank() }
            summary = if (count > 0) "$count apps" else getString(R.string.always_bypass_apps_summary)
            setOnPreferenceClickListener {
                startActivity(Intent(activity, AppManagerActivity::class.java).apply {
                    putExtra(AppManagerActivity.EXTRA_MODE, AppManagerActivity.MODE_ALWAYS_BYPASS)
                })
                true
            }
        }

        val profileTrafficStatistics =
            findPreference<SwitchPreference>(Key.PROFILE_TRAFFIC_STATISTICS)!!
        val speedInterval = findPreference<SimpleMenuPreference>(Key.SPEED_INTERVAL)!!
        profileTrafficStatistics.isEnabled = speedInterval.value.toString() != "0"
        speedInterval.setOnPreferenceChangeListener { _, newValue ->
            profileTrafficStatistics.isEnabled = newValue.toString() != "0"
            needReload()
            true
        }

        serviceMode.setOnPreferenceChangeListener { _, _ ->
            if (DataStore.serviceState.started) SagerNet.stopService()
            true
        }

        val tunImplementation = findPreference<SimpleMenuPreference>(Key.TUN_IMPLEMENTATION)!!
        val resolveDestination = findPreference<SwitchPreference>(Key.RESOLVE_DESTINATION)!!
        val acquireWakeLock = findPreference<SwitchPreference>(Key.ACQUIRE_WAKE_LOCK)!!
        val enableClashAPI = findPreference<SwitchPreference>(Key.ENABLE_CLASH_API)!!
        enableClashAPI.setOnPreferenceChangeListener { _, newValue ->
            (activity as MainActivity?)?.refreshNavMenu(newValue as Boolean)
            needReload()
            true
        }

        findPreference<EditTextPreference>(Key.SUPPORT_ADDRESS)?.setOnPreferenceChangeListener { _, newValue ->
            (activity as MainActivity?)?.refreshSupportMenu(newValue as String?)
            true
        }

        findPreference<EditTextPreference>(Key.NEWS_URL)?.setOnPreferenceChangeListener { _, newValue ->
            (activity as MainActivity?)?.refreshNewsMenu(newValue as String?)
            true
        }

        // Developer options — hidden until tripped via 5 taps on the About
        // screen's app version. Once visible, the Remote Debug toggle is
        // available; turning it on shows a clear warning that support staff
        // get device access.
        val devCategory = findPreference<PreferenceCategory>("developerCategory")
        devCategory?.isVisible = DataStore.developerOptionsUnlocked
        findPreference<SwitchPreference>(Key.REMOTE_DEBUG_ENABLED)?.apply {
            setOnPreferenceChangeListener { pref, newValue ->
                val enabling = newValue as Boolean
                if (!enabling) {
                    (activity as MainActivity?)?.refreshRemoteDebugMenu(false)
                    return@setOnPreferenceChangeListener true
                }
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.remote_debug_enable_title)
                    .setMessage(R.string.remote_debug_enable_warning)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        DataStore.remoteDebugEnabled = true
                        (pref as SwitchPreference).isChecked = true
                        (activity as MainActivity?)?.refreshRemoteDebugMenu(true)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
                // Defer state change until the user confirms.
                false
            }
        }

        findPreference<SwitchPreference>(Key.OVERSEAS_MODE)?.apply {
            icon = emojiIcon("🏖")
            setOnPreferenceChangeListener { _, newValue ->
                // Re-evaluate the indicator immediately so the user sees
                // feedback without leaving the settings screen, and ask
                // the service to reload so the new routing rules take
                // effect.
                DataStore.overseasMode = newValue as Boolean
                (activity as MainActivity?)?.refreshOverseasIndicator()
                needReload()
                true
            }
        }

        mixedPort.onPreferenceChangeListener = reloadListener
        appendHttpProxy.onPreferenceChangeListener = reloadListener
        showDirectSpeed.onPreferenceChangeListener = reloadListener
        trafficSniffing.onPreferenceChangeListener = reloadListener
        bypassLan.onPreferenceChangeListener = reloadListener
        bypassLanInCore.onPreferenceChangeListener = reloadListener
        mtu.onPreferenceChangeListener = reloadListener

        enableFakeDns.onPreferenceChangeListener = reloadListener
        remoteDns.onPreferenceChangeListener = reloadListener
        directDns.onPreferenceChangeListener = reloadListener
        enableDnsRouting.onPreferenceChangeListener = reloadListener

        ipv6Mode.onPreferenceChangeListener = reloadListener
        allowAccess.onPreferenceChangeListener = reloadListener

        resolveDestination.onPreferenceChangeListener = reloadListener
        tunImplementation.onPreferenceChangeListener = reloadListener
        acquireWakeLock.onPreferenceChangeListener = reloadListener
        globalCustomConfig.onPreferenceChangeListener = reloadListener
    }

    // Tapping the nested "Advanced settings" PreferenceScreen: show it in-place
    // (the whole tree is already inflated, so bindings stay intact) and route
    // Back to the root screen instead of leaving Settings.
    override fun onNavigateToScreen(preferenceScreen: PreferenceScreen) {
        showSubScreen(preferenceScreen)
    }

    private fun showSubScreen(screen: PreferenceScreen) {
        setPreferenceScreen(screen)
        settingsToolbar()?.title = screen.title
        subScreenBack?.remove()
        subScreenBack = requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) {
            returnToRoot()
        }
    }

    private fun returnToRoot() {
        rootScreen?.let { setPreferenceScreen(it) }
        settingsToolbar()?.setTitle(R.string.settings)
        subScreenBack?.remove()
        subScreenBack = null
    }

    // The toolbar lives in the host SettingsFragment (in fragment_holder); this
    // preference fragment is added to the same FM in a nested container, so it's
    // not our parentFragment.
    private fun settingsToolbar() =
        (parentFragmentManager.findFragmentById(R.id.fragment_holder) as? SettingsFragment)?.toolbar

    override fun onResume() {
        super.onResume()

        if (::isProxyApps.isInitialized) {
            isProxyApps.isChecked = DataStore.proxyApps
        }
        if (::globalCustomConfig.isInitialized) {
            globalCustomConfig.notifyChanged()
        }
    }

    /** Render an emoji into a 24dp bitmap so it can live as a Preference
     *  icon. Preference.icon takes a Drawable, not a View, so the simplest
     *  way to use an emoji here is to draw it to a bitmap once at fragment
     *  creation. */
    private fun emojiIcon(emoji: String, sizeDp: Int = 24): android.graphics.drawable.Drawable {
        val ctx = requireContext()
        val size = (sizeDp * ctx.resources.displayMetrics.density).toInt()
        val bmp = android.graphics.Bitmap.createBitmap(
            size, size, android.graphics.Bitmap.Config.ARGB_8888,
        )
        val canvas = android.graphics.Canvas(bmp)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = android.graphics.Paint.Align.CENTER
            textSize = size * 0.85f
        }
        val y = size / 2f - (paint.descent() + paint.ascent()) / 2
        canvas.drawText(emoji, size / 2f, y, paint)
        return android.graphics.drawable.BitmapDrawable(ctx.resources, bmp)
    }

}