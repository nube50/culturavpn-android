package io.nekohasekai.sagernet.news

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.yggdrasil.YggdrasilBean
import io.nekohasekai.sagernet.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Background poller that pulls the news feed every [POLL_INTERVAL_MS] while
 * the VPN is connected and a [DataStore.newsUrl] is configured. Items the
 * server marks `push: true` produce an Android notification on first sight.
 *
 * Lifecycle: [start] is called once from `ProxyInstance.launch`, [stop] from
 * its `close`. The poller silently no-ops if the URL is empty or VPN is down.
 */
object NewsPoller {

    private const val POLL_INTERVAL_MS = 30L * 60_000L
    private const val FIRST_POLL_DELAY_MS = 5_000L
    private const val CHANNEL_ID = "simbabox_news"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        ensureChannel()
        job = scope.launch {
            // small delay so the first peer has time to come UP
            delay(FIRST_POLL_DELAY_MS)
            while (isActive) {
                runCatching { pollOnce() }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun pollOnce() {
        if (DataStore.serviceState != BaseService.State.Connected) return
        val fromSettings = DataStore.newsUrl.orEmpty()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        // The active Yggdrasil profile carries its own feed URL that isn't in
        // the user's global list. Union them here so a profile switch cleanly
        // swaps the per-profile feed without touching the shared settings.
        val fromActiveProfile = runCatching {
            val id = DataStore.currentProfile
            if (id <= 0) return@runCatching null
            val ent = SagerDatabase.proxyDao.getById(id) ?: return@runCatching null
            (ent.requireBean() as? YggdrasilBean)?.configFeedUrl?.trim()
        }.getOrNull()
        val urls = (fromSettings + listOfNotNull(fromActiveProfile?.takeIf { it.isNotEmpty() }))
            .distinct()
            .toList()
        if (urls.isEmpty()) return
        for (url in urls) {
            val fresh = NewsFeedFetcher.fetchFeed(url).getOrNull() ?: continue
            val newlyPush = NewsStore.mergeFeed(url, fresh)
            for (item in newlyPush) notify(item)
        }
    }

    private fun notify(item: NewsItem) {
        val ctx = SagerNet.application
        val mgr = ctx.getSystemService(NotificationManager::class.java) ?: return
        val intent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("nav_target", "news")
            putExtra("news_feed_url", item.feedUrl)
            putExtra("news_id", item.id)
        }
        val pi = PendingIntent.getActivity(
            ctx, item.storeKey.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val priority = when (item.severity) {
            NewsItem.Severity.CRITICAL -> NotificationCompat.PRIORITY_HIGH
            NewsItem.Severity.WARNING  -> NotificationCompat.PRIORITY_DEFAULT
            NewsItem.Severity.INFO     -> NotificationCompat.PRIORITY_LOW
        }
        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_baseline_campaign_24)
            .setContentTitle(item.title)
            .setContentText(item.body.lineSequence().firstOrNull()?.take(140))
            .setStyle(NotificationCompat.BigTextStyle().bigText(item.body.take(400)))
            .setPriority(priority)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setGroup("simbabox_news")
            .build()
        mgr.notify(NOTIF_TAG, item.storeKey.hashCode(), notif)
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val ctx = SagerNet.application
        val mgr = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            ctx.getString(R.string.news_notification_channel),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = ctx.getString(R.string.news_notification_channel_desc)
        }
        mgr.createNotificationChannel(ch)
    }

    private const val NOTIF_TAG = "simbabox_news"
}
