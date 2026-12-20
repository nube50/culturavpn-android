package io.nekohasekai.sagernet.support

import io.nekohasekai.sagernet.SagerNet
import org.json.JSONObject
import java.io.File

/**
 * Append-only JSONL store for support chat messages, partitioned by Yggdrasil
 * address. Each conversation lives in its own file in cacheDir, so switching
 * profiles loads a different (or empty) thread without overwriting history.
 *
 * File layout: `support_chat_<safe_addr>.jsonl`, where colons in the IPv6 are
 * replaced with underscores and any non-hex/underscore character is collapsed.
 *
 * Line format: `{"ts": Long, "fromClient": Bool, "text": String, "sent": Bool}`.
 * Older builds stored a single `support_chat.jsonl`; the first call after the
 * upgrade migrates it into the per-address file for the current address.
 */
object SupportChatStore {

    private val cacheDir: File
        get() = SagerNet.application.cacheDir

    private val ADDR_SAFE = Regex("[^0-9a-fA-F_]")

    private fun safeAddr(address: String): String =
        ADDR_SAFE.replace(address.replace(":", "_"), "_")

    private fun fileFor(address: String): File =
        File(cacheDir, "support_chat_${safeAddr(address)}.jsonl")

    /** All known per-address conversation files (used by the send queue). */
    @Synchronized
    fun knownFiles(): List<File> {
        val dir = cacheDir
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { _, name ->
            name.startsWith("support_chat_") && name.endsWith(".jsonl")
        }?.toList() ?: emptyList()
    }

    /** Address embedded in the file name (inverse of [fileFor]). */
    fun addressOf(file: File): String {
        val n = file.name
        return n.removePrefix("support_chat_").removeSuffix(".jsonl").replace("_", ":")
    }

    @Synchronized
    fun load(address: String): List<SupportMessage> {
        if (address.isBlank()) return emptyList()
        val f = fileFor(address)
        // One-time migration: if no per-address file exists yet but the legacy
        // single-file store has data, move it under the current address.
        val legacy = File(cacheDir, "support_chat.jsonl")
        if (!f.exists() && legacy.exists() && legacy.length() > 0) {
            legacy.copyTo(f, overwrite = false)
            legacy.delete()
        }
        if (!f.exists()) return emptyList()
        return readFile(f)
    }

    /** Load all messages from a known per-address file (used by the queue). */
    @Synchronized
    fun loadFile(file: File): List<SupportMessage> = readFile(file)

    private fun readFile(f: File): List<SupportMessage> {
        val out = ArrayList<SupportMessage>()
        f.useLines { lines ->
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                try {
                    val o = JSONObject(line)
                    out.add(
                        SupportMessage(
                            ts = o.getLong("ts"),
                            fromClient = o.getBoolean("fromClient"),
                            text = o.getString("text"),
                            sent = o.optBoolean("sent", true),
                        )
                    )
                } catch (_: Exception) {
                    // Skip malformed line
                }
            }
        }
        return out
    }

    @Synchronized
    fun append(address: String, m: SupportMessage) {
        if (address.isBlank()) return
        fileFor(address).appendText(serialize(m) + "\n")
    }

    /** Atomic mark-as-sent: rewrites the per-address file with the matching ts updated. */
    @Synchronized
    fun markSent(address: String, ts: Long) {
        if (address.isBlank()) return
        markSentInFile(fileFor(address), ts)
    }

    @Synchronized
    fun markSentInFile(file: File, ts: Long) {
        if (!file.exists()) return
        val all = readFile(file).map { if (it.ts == ts && !it.sent) it.copy(sent = true) else it }
        rewrite(file, all)
    }

    @Synchronized
    fun maxTs(address: String): Long {
        if (address.isBlank()) return 0L
        val f = fileFor(address)
        if (!f.exists()) return 0L
        var max = 0L
        f.useLines { lines ->
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                try {
                    val ts = JSONObject(line).optLong("ts", 0L)
                    if (ts > max) max = ts
                } catch (_: Exception) {}
            }
        }
        return max
    }

    @Synchronized
    fun clear(address: String) {
        if (address.isBlank()) return
        fileFor(address).delete()
    }

    private fun serialize(m: SupportMessage): String =
        JSONObject().apply {
            put("ts", m.ts)
            put("fromClient", m.fromClient)
            put("text", m.text)
            put("sent", m.sent)
        }.toString()

    private fun rewrite(file: File, messages: List<SupportMessage>) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.bufferedWriter().use { w ->
            for (m in messages) {
                w.write(serialize(m))
                w.write("\n")
            }
        }
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
    }
}
