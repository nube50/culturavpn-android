package io.nekohasekai.sagernet.news

import org.json.JSONObject

/** One entry as delivered by a SimbaTask `/news.json` feed, plus local state.
 *
 *  Items live in a single store but the user may subscribe to multiple feeds
 *  (e.g. global app news + per-profile feed + extra subscriptions). The
 *  natural primary key is therefore `(feedUrl, id)` — two operators can
 *  reuse the same id without colliding.
 */
data class NewsItem(
    /** Source feed URL — empty string for legacy entries from an older
     *  single-feed store, never empty for items fetched after the multi-feed
     *  refactor. */
    val feedUrl: String,
    val id: String,
    val ts: Long,
    val title: String,
    val body: String,
    val severity: Severity,
    val push: Boolean,
    val sticky: Boolean,
    val expiresAt: Long? = null,
    /** Local-only: when the user opened this item (ms). null = unread. */
    val readAt: Long? = null,
) {
    enum class Severity { INFO, WARNING, CRITICAL }

    /** Compound primary key the local store uses. */
    val storeKey: String get() = "$feedUrl|$id"

    val read: Boolean get() = readAt != null
    fun isExpired(nowMs: Long): Boolean = expiresAt != null && expiresAt <= nowMs

    companion object {
        fun parseSeverity(raw: String?): Severity = when (raw?.lowercase()) {
            "critical" -> Severity.CRITICAL
            "warning"  -> Severity.WARNING
            else       -> Severity.INFO
        }

        /** Parse one item as delivered by the server feed. The caller knows
         *  the feedUrl context; pass it in. */
        fun fromFeedJson(feedUrl: String, o: JSONObject): NewsItem? {
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
            return NewsItem(
                feedUrl = feedUrl,
                id = id,
                ts = o.optLong("ts"),
                title = o.optString("title"),
                body = o.optString("body"),
                severity = parseSeverity(o.optString("severity")),
                push = o.optBoolean("push", false),
                sticky = o.optBoolean("sticky", false),
                expiresAt = if (o.has("expires_at") && !o.isNull("expires_at"))
                    o.optLong("expires_at").takeIf { it > 0 } else null,
            )
        }

        /** Parse one line of the local store. The feedUrl field may be
         *  missing on records written by an older app version — treat those
         *  as legacy with feedUrl = "". */
        fun fromStoreJson(o: JSONObject): NewsItem? {
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
            val feedUrl = o.optString("feedUrl", "")
            val readAt = if (o.has("readAt") && !o.isNull("readAt"))
                o.optLong("readAt").takeIf { it > 0 } else null
            return NewsItem(
                feedUrl = feedUrl,
                id = id,
                ts = o.optLong("ts"),
                title = o.optString("title"),
                body = o.optString("body"),
                severity = parseSeverity(o.optString("severity")),
                push = o.optBoolean("push", false),
                sticky = o.optBoolean("sticky", false),
                expiresAt = if (o.has("expires_at") && !o.isNull("expires_at"))
                    o.optLong("expires_at").takeIf { it > 0 } else null,
                readAt = readAt,
            )
        }
    }

    /** Serialise for the local store (keeps feedUrl + readAt). */
    fun toStoreJson(): JSONObject = JSONObject().apply {
        put("feedUrl", feedUrl)
        put("id", id)
        put("ts", ts)
        put("title", title)
        put("body", body)
        put("severity", severity.name.lowercase())
        put("push", push)
        put("sticky", sticky)
        if (expiresAt != null) put("expires_at", expiresAt)
        if (readAt != null) put("readAt", readAt)
    }
}
