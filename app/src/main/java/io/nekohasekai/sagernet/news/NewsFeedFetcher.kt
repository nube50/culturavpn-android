package io.nekohasekai.sagernet.news

import io.nekohasekai.sagernet.database.DataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URL

/**
 * HTTP client for the `/news/feed.json` + `/news/read/<id>` endpoints.
 *
 * The feed URL (e.g. `http://[201:aaaa::cabc]/news/feed.json`) comes from the
 * subscription and always points to a host inside the Yggdrasil overlay. We
 * route every request through sing-box's local mixed inbound so the VPN's own
 * UID, which otherwise bypasses the VPN, still reaches overlay addresses.
 */
object NewsFeedFetcher {

    private const val CONNECT_TIMEOUT_MS = 30_000
    private const val READ_TIMEOUT_MS = 30_000

    /** GET feedUrl → [NewsItem]. Items the client fails to parse are dropped. */
    suspend fun fetchFeed(feedUrl: String): Result<List<NewsItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = URL(feedUrl)
            val conn = openConn(url).apply { requestMethod = "GET" }
            val code = conn.responseCode
            if (code !in 200..299) {
                conn.disconnect()
                throw IOException("http $code")
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val arr = JSONObject(text).optJSONArray("items") ?: return@runCatching emptyList()
            val out = ArrayList<NewsItem>(arr.length())
            for (i in 0 until arr.length()) {
                NewsItem.fromFeedJson(feedUrl, arr.getJSONObject(i))?.let(out::add)
            }
            out
        }
    }

    /**
     * POST /news/read/<id> to let the server know this client read the item.
     *
     * [feedUrl] is the same URL used for fetchFeed — the read endpoint lives
     * on the same origin; we swap `/news/feed.json` for `/news/read/<id>`.
     */
    suspend fun sendReadReceipt(feedUrl: String, id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val base = readEndpoint(feedUrl, id)
            val conn = openConn(URL(base)).apply {
                requestMethod = "POST"
                doOutput = true
                // Empty body; the server keys the receipt on the source IPv6.
                setRequestProperty("Content-Length", "0")
            }
            conn.outputStream.close()
            val code = conn.responseCode
            conn.disconnect()
            if (code !in 200..299) throw IOException("http $code")
            Unit
        }
    }

    // --- internal ----------------------------------------------------------

    internal fun readEndpoint(feedUrl: String, id: String): String {
        val uri = URI(feedUrl)
        val path = uri.rawPath ?: "/"
        val slash = path.lastIndexOf('/')
        val lastSegment = if (slash >= 0) path.substring(slash + 1) else path
        val parent = if (slash >= 0) path.substring(0, slash) else ""
        val newPath = when {
            // /<feed>.json -> /<feed>/read/<id>. Covers /news.json and any
            // per-profile feed name the server hosts on the same origin.
            lastSegment.endsWith(".json") && lastSegment != "feed.json" ->
                "$parent/${lastSegment.removeSuffix(".json")}/read/$id"
            // /.../feed.json (older layout) -> /.../read/<id>
            lastSegment == "feed.json" ->
                "$parent/read/$id"
            else -> "/news/read/$id"
        }
        return URI(
            uri.scheme, uri.userInfo, uri.host, uri.port,
            newPath, null, null,
        ).toString()
    }

    private fun openConn(url: URL): HttpURLConnection {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", DataStore.mixedPort))
        val conn = url.openConnection(proxy) as HttpURLConnection
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        return conn
    }
}
