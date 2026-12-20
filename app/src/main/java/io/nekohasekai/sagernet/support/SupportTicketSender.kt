package io.nekohasekai.sagernet.support

import io.nekohasekai.sagernet.database.DataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.matsuri.nb4a.utils.SendLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.Base64
import java.util.zip.GZIPOutputStream

object SupportTicketSender {

    // Real-world networks over Yggdrasil can have multi-second stalls during
    // path rediscovery or peer flaps. Pad the ticket submission generously so
    // we don't give up before a slow but recoverable overlay has a chance.
    private const val CONNECT_TIMEOUT_MS = 90_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val TICKET_MAX_ATTEMPTS = 2

    // Raw log tail attached to each ticket (compressed before send).
    private const val LOG_TAIL_BYTES = 1024L * 1024 // 1 MB raw; ~100–200 KB gzipped

    // Matches "[ipv6]:port" strictly; captures 1=ipv6 address without brackets, 2=port.
    private val ADDRESS_REGEX = Regex("""^\[([0-9a-fA-F:]+)]:(\d{1,5})$""")

    // --- Ticket ------------------------------------------------------------

    suspend fun send(address: String, description: String): Result<Unit> = withContext(Dispatchers.IO) {
        val base = resolveBase(address).getOrElse { return@withContext Result.failure(it) }
        val body = JSONObject().apply {
            put("description", description)
            put("timestamp", System.currentTimeMillis() / 1000)
            runCatching { buildLogTailBase64() }.getOrNull()?.let {
                put("log_tail_gz_b64", it)
            }
        }.toString().toByteArray()

        val url = URL("$base/ticket")
        postWithRetry(url, body, TICKET_MAX_ATTEMPTS).map { }
    }

    // --- Chat --------------------------------------------------------------

    /** Send a chat message from the client to the operator. */
    suspend fun sendChatMessage(address: String, text: String): Result<Unit> = withContext(Dispatchers.IO) {
        val base = resolveBase(address).getOrElse { return@withContext Result.failure(it) }
        val body = JSONObject().apply { put("text", text) }.toString().toByteArray()
        val url = URL("$base/chat/send")
        postWithRetry(url, body, attempts = 1).map { }
    }

    /**
     * Poll the server for messages newer than [sinceMs]. Returns raw entries as
     * they arrived; the caller decides which ones are new.
     */
    suspend fun poll(address: String, sinceMs: Long): Result<List<SupportMessage>> = withContext(Dispatchers.IO) {
        val base = resolveBase(address).getOrElse { return@withContext Result.failure(it) }
        val url = URL("$base/chat/poll?since=$sinceMs")
        val conn = openConn(url)
        conn.requestMethod = "GET"
        try {
            val code = conn.responseCode
            if (code !in 200..299) return@withContext Result.failure(IOException("http $code"))
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val arr = JSONObject(text).optJSONArray("messages") ?: JSONArray()
            val out = ArrayList<SupportMessage>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    SupportMessage(
                        ts = o.getLong("ts"),
                        fromClient = o.getString("from") == "client",
                        text = o.optString("text"),
                    )
                )
            }
            Result.success(out)
        } catch (e: Throwable) {
            Result.failure(e)
        } finally {
            conn.disconnect()
        }
    }

    // --- Internal ----------------------------------------------------------

    private fun resolveBase(address: String): Result<String> {
        val match = ADDRESS_REGEX.matchEntire(address.trim())
            ?: return Result.failure(IOException("invalid address format, expected [ipv6]:port"))
        val host = match.groupValues[1]
        val port = match.groupValues[2].toInt()
        if (port !in 1..65535) return Result.failure(IOException("invalid port: $port"))
        return Result.success("http://[$host]:$port")
    }

    private fun openConn(url: URL): HttpURLConnection {
        // Route via sing-box local mixed inbound: SimbaBox's own UID bypasses its
        // own VPN on Android, so the kernel has no route to Yggdrasil addresses.
        // The mixed proxy hands the request to sing-box which routes overlay
        // addresses through the Yggdrasil outbound.
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", DataStore.mixedPort))
        val conn = url.openConnection(proxy) as HttpURLConnection
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        return conn
    }

    private fun postWithRetry(url: URL, body: ByteArray, attempts: Int): Result<String> {
        var lastError: Throwable? = null
        repeat(attempts) { attempt ->
            try {
                val conn = openConn(url)
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                val respText = try {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } catch (_: Exception) { "" }
                conn.disconnect()
                if (code in 200..299) return Result.success(respText)
                lastError = IOException("http $code")
            } catch (e: Throwable) {
                lastError = e
            }
            if (attempt < attempts - 1) {
                try {
                    Thread.sleep(1000L * (attempt + 1))
                } catch (_: InterruptedException) {
                }
            }
        }
        return Result.failure(lastError ?: IOException("unknown"))
    }

    private fun buildLogTailBase64(): String? {
        val raw = SendLog.getNekoLog(LOG_TAIL_BYTES)
        if (raw.isEmpty()) return null
        val gz = ByteArrayOutputStream(raw.size / 4)
        GZIPOutputStream(gz).use { it.write(raw) }
        return Base64.getEncoder().encodeToString(gz.toByteArray())
    }
}
