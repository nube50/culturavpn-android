package io.nekohasekai.sagernet.news

import io.nekohasekai.sagernet.SagerNet
import org.json.JSONObject
import java.io.File

/**
 * Append-only JSONL store for news items, kept in app cacheDir so the feed
 * survives app restarts without touching the Room database.
 *
 * Items live under a compound primary key `(feedUrl, id)`. The user may
 * subscribe to several feeds (global news + per-profile feed + extras), and
 * different operators are free to use the same item id. The store keeps
 * `readAt` per `(feedUrl, id)` so reading an item in feed A doesn't dismiss
 * the same id in feed B.
 *
 * Merge policy per fetched feed:
 *   * Unknown (feedUrl, id) — append; if `push: true`, the caller is told.
 *   * Known (feedUrl, id) — refresh content fields (title/body/flags edited
 *     server-side), preserve local `readAt`.
 *   * Items no longer present in the feed are kept locally — operators may
 *     drop them once they expire, but the user can still scroll history.
 */
object NewsStore {

    private val file: File
        get() = File(SagerNet.application.cacheDir, "news.jsonl")

    @Synchronized
    fun load(): List<NewsItem> {
        val f = file
        if (!f.exists()) return emptyList()
        val out = ArrayList<NewsItem>()
        f.useLines { lines ->
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                try {
                    NewsItem.fromStoreJson(JSONObject(line))?.let(out::add)
                } catch (_: Exception) {
                    // malformed line — skip
                }
            }
        }
        // Last write wins per compound key (store is append-only).
        return out.groupBy { it.storeKey }.map { it.value.last() }
            .sortedByDescending { it.ts }
    }

    @Synchronized
    fun save(all: Collection<NewsItem>): Unit {
        val f = file
        f.parentFile?.mkdirs()
        f.writeText(buildString {
            for (item in all) {
                append(item.toStoreJson().toString()).append('\n')
            }
        })
    }

    /**
     * Merge a fresh batch from one feed. Returns items that transitioned from
     * "we have not shown this before" to "now present and push-worthy" — the
     * caller fires notifications for those.
     *
     * Items from other feeds in the local store are left untouched.
     */
    @Synchronized
    fun mergeFeed(feedUrl: String, fresh: List<NewsItem>): List<NewsItem> {
        val all = load().associateBy { it.storeKey }.toMutableMap()
        val newlyPush = ArrayList<NewsItem>()
        for (item in fresh) {
            // Defensive: caller passes feedUrl; ensure items carry it.
            val normalized = if (item.feedUrl == feedUrl) item
                             else item.copy(feedUrl = feedUrl)
            val existing = all[normalized.storeKey]
            if (existing == null) {
                all[normalized.storeKey] = normalized
                if (normalized.push) newlyPush += normalized
            } else {
                // Refresh content; keep readAt.
                all[normalized.storeKey] = normalized.copy(readAt = existing.readAt)
            }
        }
        save(all.values)
        return newlyPush
    }

    /** Mark the (feedUrl, id) item as read locally. Returns updated item. */
    @Synchronized
    fun markRead(feedUrl: String, id: String,
                 nowMs: Long = System.currentTimeMillis()): NewsItem? {
        val key = "$feedUrl|$id"
        val all = load().associateBy { it.storeKey }.toMutableMap()
        val item = all[key] ?: return null
        if (item.readAt != null) return item
        val updated = item.copy(readAt = nowMs)
        all[key] = updated
        save(all.values)
        return updated
    }

    /** Look up a single item by (feedUrl, id). */
    @Synchronized
    fun find(feedUrl: String, id: String): NewsItem? =
        load().firstOrNull { it.feedUrl == feedUrl && it.id == id }
}
