package io.nekohasekai.sagernet.ui

import android.Manifest.permission.POST_NOTIFICATIONS
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.RemoteException
import android.view.KeyEvent
import android.view.MenuItem
import androidx.activity.addCallback
import androidx.annotation.IdRes
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.navigation.NavigationView
import com.google.android.material.snackbar.Snackbar
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.GroupType
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.aidl.SpeedDisplayData
import io.nekohasekai.sagernet.aidl.TrafficData
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.SubscriptionBean
import io.nekohasekai.sagernet.fmt.yggdrasil.YggdrasilBean
import io.nekohasekai.sagernet.database.preference.OnPreferenceDataStoreChangeListener
import io.nekohasekai.sagernet.databinding.LayoutMainBinding
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.KryoConverters
import io.nekohasekai.sagernet.fmt.PluginEntry
import io.nekohasekai.sagernet.group.GroupInterfaceAdapter
import io.nekohasekai.sagernet.group.GroupUpdater
import io.nekohasekai.sagernet.ktx.alert
import io.nekohasekai.sagernet.ktx.isPlay
import io.nekohasekai.sagernet.ktx.isPreview
import io.nekohasekai.sagernet.ktx.launchCustomTab
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.parseProxies
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.utils.AppUpdater
import moe.matsuri.nb4a.utils.Util
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File

class MainActivity : ThemedActivity(),
    SagerConnection.Callback,
    OnPreferenceDataStoreChangeListener,
    NavigationView.OnNavigationItemSelectedListener {

    lateinit var binding: LayoutMainBinding
    lateinit var navigation: NavigationView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = LayoutMainBinding.inflate(layoutInflater)
        binding.fab.initProgress(binding.fabProgress)
        if (themeResId !in intArrayOf(
                R.style.Theme_SagerNet_Black
            )
        ) {
            navigation = binding.navView
            binding.drawerLayout.removeView(binding.navViewBlack)
        } else {
            navigation = binding.navViewBlack
            binding.drawerLayout.removeView(binding.navView)
        }
        navigation.setNavigationItemSelectedListener(this)
        navigation.menu.findItem(R.id.nav_remote_debug)?.isVisible =
            DataStore.remoteDebugEnabled

        if (savedInstanceState == null) {
            displayFragmentWithId(R.id.nav_configuration)
        }
        onBackPressedDispatcher.addCallback {
            if (supportFragmentManager.findFragmentById(R.id.fragment_holder) is ConfigurationFragment) {
                moveTaskToBack(true)
            } else {
                displayFragmentWithId(R.id.nav_configuration)
            }
        }

        binding.fab.setOnClickListener {
            if (DataStore.serviceState.canStop) SagerNet.stopService() else connect.launch(
                null
            )
        }
        binding.stats.setOnClickListener { if (DataStore.serviceState.connected) binding.stats.testConnection() }

        setContentView(binding.root)
        changeState(BaseService.State.Idle)
        connection.connect(this, this)
        DataStore.configurationStore.registerChangeListener(this)
        GroupManager.userInterface = GroupInterfaceAdapter(this)

        if (intent?.action == Intent.ACTION_VIEW
            || intent?.getStringExtra("nav_target") == "news") {
            onNewIntent(intent)
        }
        handleUpdateIntent(intent)

        refreshNavMenu(DataStore.enableClashAPI)

        // sdk 33 notification
        if (Build.VERSION.SDK_INT >= 33) {
            val checkPermission =
                ContextCompat.checkSelfPermission(this@MainActivity, POST_NOTIFICATIONS)
            if (checkPermission != PackageManager.PERMISSION_GRANTED) {
                //动态申请
                ActivityCompat.requestPermissions(
                    this@MainActivity, arrayOf(POST_NOTIFICATIONS), 0
                )
            }
        }

        if (isPreview) {
            MaterialAlertDialogBuilder(this)
                .setTitle(BuildConfig.PRE_VERSION_NAME)
                .setMessage(R.string.preview_version_hint)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }

        maybeAskIgnoreBatteryOptimizations()

        // Periodic app update check every 6 hours (10:00-21:00 local time)
        if (savedInstanceState == null && DataStore.autoCheckUpdate) {
            startUpdateChecker()
        }
    }

    /**
     * One-shot dialog at first launch asking the user to whitelist the app
     * from Android's battery optimisations. The VPN is a long-lived
     * foreground service; without the exemption Doze mode can suspend
     * Yggdrasil's peer maintenance and the user sees mysterious dropouts.
     * Records that the prompt was shown so we never bother the user twice.
     */
    @SuppressLint("BatteryLife")
    private fun maybeAskIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (DataStore.batteryOptHintShown) return
        val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            DataStore.batteryOptHintShown = true
            return
        }
        DataStore.batteryOptHintShown = true
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.battery_opt_dialog_title)
            .setMessage(R.string.battery_opt_dialog_message)
            .setPositiveButton(R.string.battery_opt_dialog_open) { _, _ ->
                runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName"),
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }
            .setNegativeButton(R.string.battery_opt_dialog_later, null)
            .show()
    }

    private var updateCheckHandler: android.os.Handler? = null
    private var updateCheckRunnable: Runnable? = null
    var isForeground = false
    private var pendingUpdate: AppUpdater.UpdateInfo? = null

    private fun startUpdateChecker() {
        // Drop cached updater artifacts of the running (already installed) or
        // older versions; a fresher pending .part survives to be resumed.
        runOnDefaultDispatcher {
            try {
                AppUpdater.cleanupApkCache(this@MainActivity)
            } catch (e: Exception) {
                Logs.w(e)
            }
        }
        updateCheckHandler = android.os.Handler(mainLooper)
        updateCheckRunnable = object : Runnable {
            override fun run() {
                // Only 10:00-21:00 local time
                val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
                if (hour < 10 || hour >= 21) {
                    updateCheckHandler?.postDelayed(this, 60 * 60 * 1000L) // retry in 1h
                    return
                }
                // Throttle: at least 6h since last check
                val now = System.currentTimeMillis()
                val interval = 6 * 60 * 60 * 1000L
                if (now - DataStore.lastUpdateCheck < interval) {
                    updateCheckHandler?.postDelayed(this, interval - (now - DataStore.lastUpdateCheck))
                    return
                }

                runOnDefaultDispatcher {
                    try {
                        val update = AppUpdater.checkUpdate()
                        if (update == null) {
                            // No update — throttle for 6h
                            DataStore.lastUpdateCheck = System.currentTimeMillis()
                            updateCheckHandler?.postDelayed(updateCheckRunnable!!, interval)
                            return@runOnDefaultDispatcher
                        }
                        // Update found — don't set lastUpdateCheck,
                        // so it will re-check on next app start if user declines
                        onMainDispatcher {
                            if (isForeground) {
                                showUpdateDialog(update)
                            } else {
                                pendingUpdate = update
                                showUpdateNotification(update)
                            }
                        }
                    } catch (e: Exception) {
                        Logs.w("Auto-update check failed: ${e.readableMessage}")
                    }
                    updateCheckHandler?.postDelayed(updateCheckRunnable!!, interval)
                }
            }
        }
        // First check after 10 seconds
        updateCheckHandler?.postDelayed(updateCheckRunnable!!, 10_000)
    }

    private fun showUpdateNotification(update: AppUpdater.UpdateInfo) {
        try {
            val nm = getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            // Don't spam — skip if notification already shown
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (nm.activeNotifications.any { it.id == 9998 }) return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    android.app.NotificationChannel("app_update", "App Update", android.app.NotificationManager.IMPORTANCE_HIGH)
                )
            }
            val intent = android.content.Intent(this, MainActivity::class.java).apply {
                flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
                action = "io.nekohasekai.sagernet.APP_UPDATE"
                putExtra("update_name", update.versionName)
                putExtra("update_url", update.downloadUrl)
                putExtra("update_file", update.fileName)
            }
            val pi = android.app.PendingIntent.getActivity(this, 9998, intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE)
            val notification = androidx.core.app.NotificationCompat.Builder(this, "app_update")
                .setSmallIcon(R.drawable.ic_baseline_system_update_24)
                .setContentTitle(getString(R.string.update_dialog_title))
                .setContentText(update.versionName)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                .build()
            nm.notify(9998, notification)
        } catch (_: Exception) {}
    }

    private var pendingInstallFile: File? = null

    override fun onResume() {
        super.onResume()
        isForeground = true
        refreshNavMenu(DataStore.enableClashAPI)
        refreshOverseasIndicator()
        // Reconnect binder if it died (e.g. APK updated while in background).
        // Only trigger if we expect the service to be running but lost the binder.
        if (connection.service == null && DataStore.serviceState != BaseService.State.Stopped) {
            onBinderDied()
        }
        pendingUpdate?.let { update ->
            pendingUpdate = null
            showUpdateDialog(update)
        }
        pendingInstallFile?.let { file ->
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
                AppUpdater.installApk(this, file)
            }
            pendingInstallFile = null
        }
    }

    fun showUpdateDialog(update: AppUpdater.UpdateInfo) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.update_dialog_title)
            .setMessage(
                getString(
                    R.string.update_dialog_message,
                    SagerNet.appVersionNameForDisplay,
                    update.versionName
                )
            )
            .setPositiveButton(R.string.yes) { _, _ ->
                downloadAndInstall(update)
            }
            .setNegativeButton(R.string.no, null)
            .show()
    }

    private fun handleUpdateIntent(intent: Intent?) {
        if (intent?.action == "io.nekohasekai.sagernet.APP_UPDATE") {
            intent.action = null
            // Check for extras from notification
            val name = intent.getStringExtra("update_name")
            val url = intent.getStringExtra("update_url")
            val file = intent.getStringExtra("update_file")
            if (name != null && url != null && file != null) {
                window.decorView.post {
                    showUpdateDialog(AppUpdater.UpdateInfo(name, url, file))
                }
            } else {
                // Fallback: re-check for updates
                runOnDefaultDispatcher {
                    try {
                        val update = AppUpdater.checkUpdate() ?: return@runOnDefaultDispatcher
                        onMainDispatcher { showUpdateDialog(update) }
                    } catch (_: Exception) {}
                }
            }
        }
    }

    fun downloadAndInstall(update: AppUpdater.UpdateInfo) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 32, 64, 32)
        }
        val progressBar = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal,
        ).apply {
            isIndeterminate = true
            max = 1000
        }
        val progressText = TextView(this).apply {
            textSize = 13f
            setPadding(0, 24, 0, 0)
            text = getString(R.string.update_download_connecting)
        }
        container.addView(progressBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        container.addView(progressText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        val paused = java.util.concurrent.atomic.AtomicBoolean(false)
        val discarded = java.util.concurrent.atomic.AtomicBoolean(false)
        val progressDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.update_downloading)
            .setView(container)
            .setCancelable(false)
            .setNeutralButton(R.string.update_download_pause) { _, _ -> paused.set(true) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        // The cancel button must not auto-dismiss: it opens a confirmation
        // while the download keeps running underneath.
        progressDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
            .setOnClickListener {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.update_download_cancel_confirm_title)
                    .setMessage(R.string.update_download_cancel_confirm_message)
                    .setPositiveButton(R.string.yes) { _, _ -> discarded.set(true) }
                    .setNegativeButton(R.string.no, null)
                    .show()
            }

        // Throttle UI updates to ~20 fps — the download loop runs much
        // faster than the screen refresh and flooding the main queue with
        // setProgress calls pinned the UI thread on slower devices.
        var lastUiTick = 0L
        val UI_TICK_MS = 50L

        runOnDefaultDispatcher {
            try {
                val apkFile = AppUpdater.downloadApk(
                    this@MainActivity, update,
                    shouldAbort = { paused.get() || discarded.get() },
                ) { downloaded, total ->
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastUiTick < UI_TICK_MS && downloaded != total) return@downloadApk
                    lastUiTick = now
                    runOnUiThread {
                        val dlMb = downloaded / 1024.0 / 1024.0
                        if (total > 0) {
                            val totalMb = total / 1024.0 / 1024.0
                            val pct = (downloaded * 1000 / total).toInt()
                            if (progressBar.isIndeterminate) progressBar.isIndeterminate = false
                            progressBar.progress = pct
                            progressText.text = getString(
                                R.string.update_download_progress,
                                dlMb, totalMb, pct / 10,
                            )
                        } else {
                            progressText.text = getString(
                                R.string.update_download_progress_unknown, dlMb,
                            )
                        }
                    }
                }
                onMainDispatcher {
                    progressDialog.dismiss()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                        pendingInstallFile = apkFile
                        Toast.makeText(this@MainActivity, R.string.update_install_permission, Toast.LENGTH_LONG).show()
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } else {
                        AppUpdater.installApk(this@MainActivity, apkFile)
                    }
                }
            } catch (e: AppUpdater.DownloadCancelledException) {
                val discard = discarded.get()
                if (discard) AppUpdater.discardDownload(this@MainActivity, update)
                onMainDispatcher {
                    progressDialog.dismiss()
                    Toast.makeText(
                        this@MainActivity,
                        if (discard) R.string.update_download_cancelled
                        else R.string.update_download_paused,
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                Logs.w(e)
                onMainDispatcher {
                    progressDialog.dismiss()
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.update_download_failed, e.readableMessage),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    fun refreshNavMenu(clashApi: Boolean) {
        if (::navigation.isInitialized) {
            navigation.menu.findItem(R.id.nav_traffic)?.isVisible = clashApi
            navigation.menu.findItem(R.id.nav_support)?.isVisible =
                !DataStore.supportAddress.isNullOrBlank()
            navigation.menu.findItem(R.id.nav_remote_debug)?.isVisible =
                DataStore.remoteDebugEnabled
            refreshNewsMenu()
        }
    }

    fun refreshSupportMenu(address: String?) {
        if (::navigation.isInitialized) {
            navigation.menu.findItem(R.id.nav_support)?.isVisible = !address.isNullOrBlank()
        }
    }

    fun refreshRemoteDebugMenu(enabled: Boolean) {
        if (::navigation.isInitialized) {
            navigation.menu.findItem(R.id.nav_remote_debug)?.isVisible = enabled
        }
    }

    /** Show or hide the 🏖 overseas-mode indicator hosted by
     *  [ConfigurationFragment]'s toolbar (right after "SimbaBox", before the
     *  connection circle). Tapping the indicator opens the explanatory
     *  dialog. The lookup walks through to the active configuration fragment
     *  so other top-level fragments don't need their own indicator copy. */
    fun refreshOverseasIndicator() {
        val frag = supportFragmentManager.findFragmentById(R.id.fragment_holder)
                as? ConfigurationFragment ?: return
        frag.refreshOverseasIndicator()
    }

    /** Show the explanatory dialog from anywhere — the indicator's tap
     *  handler in ConfigurationFragment routes through here. */
    fun showOverseasModeDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.overseas_mode_dialog_title)
            .setMessage(R.string.overseas_mode_dialog_message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /**
     * Re-evaluates "Важная информация" menu visibility. When [explicitUrl] is
     * supplied (e.g. from the settings screen editing newsUrl live), we trust
     * it as the new global list; otherwise we union the user's global feed
     * list with the active profile's subscription-bound configFeedUrl.
     */
    fun refreshNewsMenu(explicitUrl: String? = null) {
        if (!::navigation.isInitialized) return
        val item = navigation.menu.findItem(R.id.nav_news) ?: return
        val fromSettings = explicitUrl ?: DataStore.newsUrl
        if (!fromSettings.isNullOrBlank()) {
            item.isVisible = true
            return
        }
        // No global feeds → fall back on the active profile's own feed. Room
        // access goes through the IO dispatcher; the item stays hidden until
        // the lookup returns, which is fine for a menu entry.
        item.isVisible = false
        lifecycleScope.launch {
            val hasFeed = withContext(Dispatchers.IO) {
                val id = DataStore.currentProfile
                if (id <= 0) return@withContext false
                val ent = SagerDatabase.proxyDao.getById(id) ?: return@withContext false
                val bean = runCatching { ent.requireBean() as? YggdrasilBean }.getOrNull()
                !bean?.configFeedUrl.isNullOrBlank()
            }
            if (hasFeed) item.isVisible = true
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)

        handleUpdateIntent(intent)

        // News push taps arrive with nav_target=news + feed/id extras; open
        // the detail view directly instead of dropping the user on the main
        // screen. Strip the extras so onResume doesn't re-trigger navigation.
        if (intent.getStringExtra("nav_target") == "news") {
            val feedUrl = intent.getStringExtra("news_feed_url").orEmpty()
            val newsId = intent.getStringExtra("news_id")
            intent.removeExtra("nav_target")
            intent.removeExtra("news_feed_url")
            intent.removeExtra("news_id")
            if (!newsId.isNullOrBlank()) {
                displayFragment(NewsDetailFragment.create(feedUrl, newsId))
            } else {
                displayFragment(NewsFragment())
            }
            return
        }

        val uri = intent.data ?: return

        // Handle APK download links from GitLab releases
        if (uri.scheme == "https" && uri.host == "gitlab.com"
            && uri.path?.contains("/packages/generic/culturavpn/") == true
            && uri.path?.endsWith(".apk") == true
        ) {
            val fileName = uri.lastPathSegment ?: "update.apk"
            val update = AppUpdater.UpdateInfo(
                versionName = fileName,
                downloadUrl = uri.toString(),
                fileName = fileName
            )
            downloadAndInstall(update)
            return
        }

        runOnDefaultDispatcher {
            if (uri.scheme == "sn" && uri.host == "subscription" || uri.scheme == "clash") {
                importSubscription(uri)
            } else {
                importProfile(uri)
            }
        }
    }

    fun urlTest(): Int {
        if (!DataStore.serviceState.connected || connection.service == null) {
            error("not started")
        }
        return connection.service!!.urlTest()
    }

    suspend fun importSubscription(uri: Uri) {
        val group: ProxyGroup

        val url = uri.getQueryParameter("url")
        if (!url.isNullOrBlank()) {
            group = ProxyGroup(type = GroupType.SUBSCRIPTION)
            val subscription = SubscriptionBean()
            group.subscription = subscription

            // cleartext format
            subscription.link = url
            group.name = uri.getQueryParameter("name")
        } else {
            val data = uri.encodedQuery.takeIf { !it.isNullOrBlank() } ?: return
            try {
                group = KryoConverters.deserialize(
                    ProxyGroup().apply { export = true }, Util.zlibDecompress(Util.b64Decode(data))
                ).apply {
                    export = false
                }
            } catch (e: Exception) {
                onMainDispatcher {
                    alert(e.readableMessage).show()
                }
                return
            }
        }

        val name = group.name.takeIf { !it.isNullOrBlank() } ?: group.subscription?.link
        ?: group.subscription?.token
        if (name.isNullOrBlank()) return

        group.name = group.name.takeIf { !it.isNullOrBlank() }
            ?: ("Subscription #" + System.currentTimeMillis())

        onMainDispatcher {

            displayFragmentWithId(R.id.nav_group)

            MaterialAlertDialogBuilder(this@MainActivity).setTitle(R.string.subscription_import)
                .setMessage(getString(R.string.subscription_import_message, name))
                .setPositiveButton(R.string.yes) { _, _ ->
                    runOnDefaultDispatcher {
                        finishImportSubscription(group)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()

        }

    }

    private suspend fun finishImportSubscription(subscription: ProxyGroup) {
        GroupManager.createGroup(subscription)
        GroupUpdater.startUpdate(subscription, true)
    }

    suspend fun importProfile(uri: Uri) {
        val profile = try {
            parseProxies(uri.toString()).getOrNull(0) ?: error(getString(R.string.no_proxies_found))
        } catch (e: Exception) {
            onMainDispatcher {
                alert(e.readableMessage).show()
            }
            return
        }

        onMainDispatcher {
            MaterialAlertDialogBuilder(this@MainActivity).setTitle(R.string.profile_import)
                .setMessage(getString(R.string.profile_import_message, profile.displayName()))
                .setPositiveButton(R.string.yes) { _, _ ->
                    runOnDefaultDispatcher {
                        finishImportProfile(profile)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

    }

    private suspend fun finishImportProfile(profile: AbstractBean) {
        val targetId = DataStore.selectedGroupForImport()

        ProfileManager.createProfile(targetId, profile)

        onMainDispatcher {
            displayFragmentWithId(R.id.nav_configuration)

            snackbar(resources.getQuantityString(R.plurals.added, 1, 1)).show()
        }
    }

    override fun missingPlugin(profileName: String, pluginName: String) {
        val pluginEntity = PluginEntry.find(pluginName)

        // unknown exe or neko plugin
        if (pluginEntity == null) {
            snackbar(getString(R.string.plugin_unknown, pluginName)).show()
            return
        }

        // official exe

        MaterialAlertDialogBuilder(this).setTitle(R.string.missing_plugin)
            .setMessage(
                getString(
                    R.string.profile_requiring_plugin, profileName, pluginEntity.displayName
                )
            )
            .setPositiveButton(R.string.action_download) { _, _ ->
                showDownloadDialog(pluginEntity)
            }
            .setNeutralButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.action_learn_more) { _, _ ->
                launchCustomTab("https://matsuridayo.github.io/nb4a-plugin/")
            }
            .show()
    }

    private fun showDownloadDialog(pluginEntry: PluginEntry) {
        var index = 0
        var playIndex = -1
        var fdroidIndex = -1

        val items = mutableListOf<String>()
        if (pluginEntry.downloadSource.playStore) {
            items.add(getString(R.string.install_from_play_store))
            playIndex = index++
        }
        if (pluginEntry.downloadSource.fdroid) {
            items.add(getString(R.string.install_from_fdroid))
            fdroidIndex = index++
        }

        items.add(getString(R.string.download))
        val downloadIndex = index

        MaterialAlertDialogBuilder(this).setTitle(pluginEntry.name)
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    playIndex -> launchCustomTab("https://play.google.com/store/apps/details?id=${pluginEntry.packageName}")
                    fdroidIndex -> launchCustomTab("https://f-droid.org/packages/${pluginEntry.packageName}/")
                    downloadIndex -> launchCustomTab(pluginEntry.downloadSource.downloadLink)
                }
            }
            .show()
    }

    override fun onNavigationItemSelected(item: MenuItem): Boolean {
        if (item.isChecked) binding.drawerLayout.closeDrawers() else {
            return displayFragmentWithId(item.itemId)
        }
        return true
    }


    @SuppressLint("CommitTransaction")
    fun displayFragment(fragment: ToolbarFragment) {
        if (fragment is ConfigurationFragment) {
            binding.stats.allowShow = true
            binding.fab.show()
        } else if (!DataStore.showBottomBar) {
            binding.stats.allowShow = false
            binding.stats.performHide()
            binding.fab.hide()
        }
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragment_holder, fragment)
            .commitAllowingStateLoss()
        binding.drawerLayout.closeDrawers()
    }

    fun displayFragmentWithId(@IdRes id: Int): Boolean {
        when (id) {
            R.id.nav_configuration -> {
                displayFragment(ConfigurationFragment())
            }

            R.id.nav_group -> displayFragment(GroupFragment())
            R.id.nav_route -> displayFragment(RouteFragment())
            R.id.nav_settings -> displayFragment(SettingsFragment())
            R.id.nav_traffic -> displayFragment(WebviewFragment())
            R.id.nav_tools -> displayFragment(ToolsFragment())
            R.id.nav_logcat -> displayFragment(LogcatFragment())
            R.id.nav_help -> displayFragment(HelpFragment())
            R.id.nav_donate -> displayFragment(DonateFragment())
            R.id.nav_about -> displayFragment(AboutFragment())
            R.id.nav_support -> displayFragment(SupportRequestFragment())
            R.id.nav_news -> displayFragment(NewsFragment())
            R.id.nav_remote_debug -> displayFragment(RemoteDebugFragment())

            else -> return false
        }
        navigation.menu.findItem(id).isChecked = true
        return true
    }

    private fun changeState(
        state: BaseService.State,
        msg: String? = null,
        animate: Boolean = false,
    ) {
        DataStore.serviceState = state

        binding.fab.changeState(state, DataStore.serviceState, animate)
        binding.stats.changeState(state)
        if (msg != null) snackbar(getString(R.string.vpn_error, msg)).show()
    }

    override fun snackbarInternal(text: CharSequence): Snackbar {
        return Snackbar.make(binding.coordinator, text, Snackbar.LENGTH_LONG).apply {
            if (binding.fab.isShown) {
                anchorView = binding.fab
            }
            // TODO
        }
    }

    override fun stateChanged(state: BaseService.State, profileName: String?, msg: String?) {
        changeState(state, msg, true)
    }

    val connection = SagerConnection(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND, true)
    override fun onServiceConnected(service: ISagerNetService) = changeState(
        try {
            BaseService.State.values()[service.state]
        } catch (_: RemoteException) {
            BaseService.State.Stopped
        }
    )

    override fun onServiceDisconnected() = changeState(BaseService.State.Stopped)
    override fun onBinderDied() {
        connection.disconnect(this)
        connection.connect(this, this)
    }

    private val connect = registerForActivityResult(VpnRequestActivity.StartService()) {
        if (it) snackbar(R.string.vpn_permission_denied).show()
    }

    // may NOT called when app is in background
    // ONLY do UI update here, write DB in bg process
    override fun cbSpeedUpdate(stats: SpeedDisplayData) {
        binding.stats.updateSpeed(stats.txRateProxy, stats.rxRateProxy)
    }

    override fun cbTrafficUpdate(data: TrafficData) {
        runOnDefaultDispatcher {
            ProfileManager.postUpdate(data)
        }
    }

    override fun cbSelectorUpdate(id: Long) {
        val old = DataStore.selectedProxy
        DataStore.selectedProxy = id
        DataStore.currentProfile = id
        runOnDefaultDispatcher {
            ProfileManager.postUpdate(old, true)
            ProfileManager.postUpdate(id, true)
        }
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        when (key) {
            Key.SERVICE_MODE -> onBinderDied()
            Key.PROXY_APPS, Key.BYPASS_MODE, Key.INDIVIDUAL -> {
                if (DataStore.serviceState.canStop) {
                    snackbar(getString(R.string.need_reload)).setAction(R.string.apply) {
                        SagerNet.reloadService()
                    }.show()
                }
            }
        }
    }

    override fun onStart() {
        connection.updateConnectionId(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND)
        super.onStart()
    }

    override fun onStop() {
        isForeground = false
        connection.updateConnectionId(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_BACKGROUND)
        super.onStop()
    }

    override fun onDestroy() {
        updateCheckRunnable?.let { updateCheckHandler?.removeCallbacks(it) }
        super.onDestroy()
        GroupManager.userInterface = null
        DataStore.configurationStore.unregisterChangeListener(this)
        connection.disconnect(this)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (super.onKeyDown(keyCode, event)) return true
                binding.drawerLayout.open()
                navigation.requestFocus()
            }

            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (binding.drawerLayout.isOpen) {
                    binding.drawerLayout.close()
                    return true
                }
            }
        }

        if (super.onKeyDown(keyCode, event)) return true
        if (binding.drawerLayout.isOpen) return false

        val fragment =
            supportFragmentManager.findFragmentById(R.id.fragment_holder) as? ToolbarFragment
        return fragment != null && fragment.onKeyDown(keyCode, event)
    }

}
