package io.nekohasekai.sagernet.olcrtc

import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * One olcrtc carrier room (a Plan-B SOCKS5 exit reached via a legal RU meet
 * service). Parsed from the subscription's `olcrtcRooms[]` or the OLC1 wall feed.
 */
data class OlcrtcRoom(
    val service: String,    // "telemost" | "wbstream"
    val roomId: String,
    val key: String,        // 64-hex shared room secret
    val transport: String,  // "vp8channel" (pooled rooms)
    val expiresAtMs: Long,  // epoch ms; 0 = unknown
) {
    /** Expired if we have an expiry and it's in the past. */
    fun isExpired(nowMs: Long): Boolean = expiresAtMs in 1 until nowMs
}

/** Parse `olcrtcRooms[]` (JSON array string) into rooms, skipping malformed entries. */
fun parseOlcrtcRooms(json: String?): List<OlcrtcRoom> {
    if (json.isNullOrBlank()) return emptyList()
    return try {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val roomId = o.optString("roomId")
            val key = o.optString("key")
            if (roomId.isBlank() || key.isBlank()) return@mapNotNull null
            OlcrtcRoom(
                service = o.optString("service").ifBlank { "telemost" },
                roomId = roomId,
                key = key,
                transport = o.optString("transport").ifBlank { "vp8channel" },
                expiresAtMs = parseIso8601(o.optString("expiresAt")),
            )
        }
    } catch (e: Throwable) {
        emptyList()
    }
}

private fun parseIso8601(s: String?): Long {
    if (s.isNullOrBlank()) return 0
    return try {
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        f.parse(s)?.time ?: 0
    } catch (e: Throwable) {
        0
    }
}
