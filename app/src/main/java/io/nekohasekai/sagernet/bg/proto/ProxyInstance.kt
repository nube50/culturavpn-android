package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.ServiceNotification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.utils.YggdrasilSubscription
import kotlinx.coroutines.*
import moe.matsuri.nb4a.utils.JavaUtil

class ProxyInstance(profile: ProxyEntity, var service: BaseService.Interface? = null) :
    BoxInstance(profile) {

    var notTmp = true

    var lastSelectorGroupId = -1L
    var displayProfileName = ServiceNotification.genTitle(profile)

    // for TrafficLooper
    var looper: TrafficLooper? = null
    private var subscriptionJob: Job? = null

    // Unified Plan-B coordinator (olcrtc primary + vkturn secondary as ygg peers);
    // inert unless olcrtcEnabled. Public so the indicator (TrafficLooper) can poll its
    // per-tunnel status for the 🅱️ W/V/Y letters.
    var planBCoordinator: io.nekohasekai.sagernet.planb.PlanBCoordinator? = null
        private set

    override fun buildConfig() {
        super.buildConfig()
        lastSelectorGroupId = super.config.selectorGroupId
        //
        if (notTmp) Logs.d(config.config)
        if (notTmp && BuildConfig.DEBUG) Logs.d(JavaUtil.gson.toJson(config.trafficMap))
    }

    // only use this in temporary instance
    fun buildConfigTmp() {
        notTmp = false
        buildConfig()
    }

    override suspend fun init() {
        super.init()
        pluginConfigs.forEach { (_, plugin) ->
            val (_, content) = plugin
            Logs.d(content)
        }
    }

    override suspend fun loadConfig() {
        super.loadConfig()
    }

    override fun launch() {
        box.setAsMain()
        super.launch() // start box
        runOnDefaultDispatcher {
            looper = service?.let { TrafficLooper(it.data, this) }
            looper?.start()
        }
        // News poller — runs while VPN is up and NEWS_URL is set.
        io.nekohasekai.sagernet.news.NewsPoller.start()
        // Yggdrasil subscription: check when first peer connects + every 3 hours
        if (profile.type == ProxyEntity.TYPE_YGGDRASIL) {
            val bean = profile.yggdrasilBean
            // Unified Plan-B coordinator: drives olcrtc (primary) and/or vkturn
            // (secondary) as Yggdrasil peers when the whole ygg path is down, and owns
            // the 🅱️ W/V indicator. Armed when EITHER leg is enabled — a vkturn-only
            // profile (WB-streams off) gets the coordinator (and the V badge) too. When
            // the coordinator owns vkturn the legacy in-process path
            // (BoxInstance.setVkturnFailback) is bypassed (same gate there).
            if (bean?.olcrtcEnabled == true || bean?.vkturnEnabled == true) {
                yggdrasilInstanceMap[profile.id]?.let { ygg ->
                    val coordScope = CoroutineScope(Dispatchers.IO)
                    // The OLC1 wall lives on the SAME VK directory group as VKT1
                    // (vkturnHashGroup/Token); olcrtcFeedKey decrypts it. Under a block
                    // these let the primary refresh its room pool. Null when WB-streams is
                    // disabled → the coordinator runs vkturn-only.
                    val olcrtcT = if (bean.olcrtcEnabled == true) {
                        io.nekohasekai.sagernet.planb.OlcrtcTransport(
                            coordScope,
                            bean.olcrtcRooms ?: "",
                            bean.vkturnHashGroup ?: "",
                            bean.vkturnHashToken ?: "",
                            bean.olcrtcFeedKey ?: "",
                            peerRx = { host -> runCatching { ygg.peerRxBytes(host) }.getOrDefault(-1L) },
                            probeOk = { runCatching { ygg.probeStatus != 0L }.getOrDefault(false) },
                        )
                    } else null
                    val vkturnT = if (bean.vkturnEnabled == true
                        && !bean.vkturnPeer.isNullOrBlank()
                        && !bean.vkturnHashes.isNullOrBlank()
                        && !bean.vkturnPassword.isNullOrBlank()
                    ) {
                        io.nekohasekai.sagernet.planb.VkturnTransport(
                            coordScope,
                            bean.vkturnPeer, bean.vkturnHashes, bean.vkturnPassword,
                            bean.vkturnWorkers ?: 9,
                            bean.vkturnHashGroup ?: "",
                            bean.vkturnHashToken ?: "",
                        )
                    } else null
                    // Don't arm an empty coordinator (e.g. vkturn enabled but unconfigured).
                    if (olcrtcT != null || vkturnT != null) {
                        planBCoordinator = io.nekohasekai.sagernet.planb.PlanBCoordinator(
                            coordScope, ygg, olcrtcT, vkturnT,
                        ).also { it.start() }
                        val legs = listOfNotNull(
                            if (olcrtcT != null) "olcrtc primary" else null,
                            if (vkturnT != null) "vkturn" else null,
                        ).joinToString(" + ")
                        Logs.d("planb: coordinator armed ($legs)")
                    }
                }
            }
            if (bean != null && !bean.subscriptionUrl.isNullOrBlank()) {
                subscriptionJob = CoroutineScope(Dispatchers.IO).launch {
                    // Wait for first peer to come online.
                    // Poll aggressively so we can fetch the subscription as soon
                    // as the overlay is usable.
                    val yggInstance = yggdrasilInstanceMap[profile.id]
                    if (yggInstance != null) {
                        var waited = 0
                        while (isActive && waited < 120_000) {
                            try {
                                val peerCount = yggInstance.activePeerCount
                                if (peerCount > 0) {
                                    Logs.d("YggSubscription: first peer online (${peerCount} peers), checking...")
                                    break
                                }
                            } catch (_: Exception) {}
                            delay(500)
                            waited += 500
                        }
                    } else {
                        // No ygg instance — fallback to fixed delay
                        delay(5_000)
                    }

                    // First check, with backoff retries. updateProfile surfaces
                    // a transport failure as result.failed (any HTTP response,
                    // incl. 404, is "reached"). Two consecutive failures on the
                    // active subscription URL advance to the next in the list;
                    // each cycle starts from the primary (index 0). The backoff
                    // also rides out the connection-reset that's common right
                    // after VPN start.
                    var needsReload = false
                    var urlIdx = 0
                    var failStreak = 0
                    val backoffs = longArrayOf(0L, 5_000L, 15_000L, 30_000L)
                    for ((attempt, delayMs) in backoffs.withIndex()) {
                        if (delayMs > 0) delay(delayMs)
                        if (!isActive) break
                        val urls = subscriptionUrls(bean)
                        val url = urls.getOrElse(urlIdx) { urls.firstOrNull() ?: "" }
                        val result = YggdrasilSubscription.updateProfile(profile.id, url)
                        if (result.needsAppUpdate) notifyAppUpdate(result.minAppVersion)
                        if (!result.failed) {
                            needsReload = result.updated
                            break
                        }
                        failStreak++
                        if (failStreak >= 2 && urls.size > 1) {
                            urlIdx = (urlIdx + 1) % urls.size
                            failStreak = 0
                            Logs.d("YggSubscription: 2 failures, switching to subscription URL #$urlIdx")
                        }
                        Logs.d("YggSubscription: attempt #${attempt + 1} failed (url #$urlIdx)")
                    }

                    if (needsReload && isActive) {
                        Logs.d("YggSubscription: config changed, reloading service...")
                        SagerNet.reloadService()
                        return@launch
                    }

                    // Periodic checks every 30 minutes. Each cycle restarts at
                    // the primary URL and applies the same 2-strike failover.
                    while (isActive) {
                        delay(30 * 60 * 1000L)
                        try {
                            val urls = subscriptionUrls(bean)
                            var idx = 0
                            var streak = 0
                            var attempts = 0
                            val maxAttempts = (urls.size * 2).coerceAtLeast(1)
                            while (attempts < maxAttempts && isActive) {
                                attempts++
                                val url = urls.getOrElse(idx) { urls.firstOrNull() ?: "" }
                                val result = YggdrasilSubscription.updateProfile(profile.id, url)
                                if (result.needsAppUpdate) notifyAppUpdate(result.minAppVersion)
                                if (!result.failed) {
                                    // Reached (even a 404): done for this cycle.
                                    if (result.updated && isActive) {
                                        Logs.d("YggSubscription: config changed, reloading service...")
                                        SagerNet.reloadService()
                                        return@launch
                                    }
                                    break
                                }
                                streak++
                                if (streak >= 2 && urls.size > 1) {
                                    idx = (idx + 1) % urls.size
                                    streak = 0
                                }
                            }
                        } catch (e: Exception) {
                            Logs.w("YggSubscription loop error: ${e.message}")
                        }
                    }
                }
            }
        }
    }

    /** Subscription URL list (newline; line 0 = primary; comments/blanks skipped). */
    private fun subscriptionUrls(bean: io.nekohasekai.sagernet.fmt.yggdrasil.YggdrasilBean): List<String> {
        return (bean.subscriptionUrl ?: "").split("\n").map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
    }

    private fun notifyAppUpdate(minVersion: String?) {
        try {
            val ctx = SagerNet.application
            val nm = ctx.getSystemService(android.content.Context.NOTIFICATION_SERVICE) as NotificationManager

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel("app_update", "App Update", NotificationManager.IMPORTANCE_HIGH)
                )
            }

            val intent = Intent(ctx, MainActivity::class.java).apply {
                action = "io.nekohasekai.sagernet.APP_UPDATE"
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pi = PendingIntent.getActivity(ctx, 9999, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)

            val notification = NotificationCompat.Builder(ctx, "app_update")
                .setSmallIcon(R.drawable.ic_baseline_system_update_24)
                .setContentTitle(ctx.getString(R.string.update_dialog_title))
                .setContentText("Требуется версия $minVersion или новее")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()

            nm.notify(9999, notification)
        } catch (e: Exception) {
            Logs.w("YggSubscription: failed to show update notification: ${e.message}")
        }
    }

    override fun close() {
        io.nekohasekai.sagernet.news.NewsPoller.stop()
        planBCoordinator?.stop()
        planBCoordinator = null
        subscriptionJob?.cancel()
        subscriptionJob = null
        super.close()
        runBlocking {
            looper?.stop()
            looper = null
        }
    }
}
