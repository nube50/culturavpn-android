package io.nekohasekai.sagernet.olcrtc

import android.util.Base64
import org.json.JSONObject
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * OLC1 wall-feed: the fast-rotation room channel reachable when our IPs are
 * blocked (mirrors VK-TURN's VKT1 hashfeed on the same VK group wall). Wire
 * format (olcrtc fork pkg/olcrtc/feed.go):
 *
 *   "OLC1:" + base64Std( nonce[12] || AES-256-GCM(ciphertext||tag) )
 *   key = SHA-256(feedKey)
 *
 * Byte-identical to the Go EncryptFeed, so javax.crypto opens it directly. The
 * plaintext is the room manifest JSON {version, olcrtcRooms[...]}.
 */
object OlcrtcFeed {

    private const val PREFIX = "OLC1:"
    private const val NONCE_LEN = 12
    private const val TAG_BITS = 128

    /** Decrypt an OLC1 blob; null if not OLC1 / malformed / auth fails. */
    fun decrypt(blob: String?, feedKey: String): ByteArray? {
        if (blob == null || feedKey.isEmpty()) return null
        val b = blob.trim()
        if (!b.startsWith(PREFIX)) return null
        return try {
            val raw = Base64.decode(b.removePrefix(PREFIX), Base64.DEFAULT)
            if (raw.size < NONCE_LEN + TAG_BITS / 8) return null
            val key = MessageDigest.getInstance("SHA-256").digest(feedKey.toByteArray(Charsets.UTF_8))
            val nonce = raw.copyOfRange(0, NONCE_LEN)
            val ct = raw.copyOfRange(NONCE_LEN, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            cipher.doFinal(ct)
        } catch (e: Throwable) {
            null
        }
    }

    /**
     * Decrypt an OLC1 blob and parse its room list. The manifest JSON carries the
     * rooms under `olcrtcRooms`; we reuse [parseOlcrtcRooms] on that array.
     * Returns empty on any failure (caller falls back to the subscription rooms).
     */
    fun parseFeed(blob: String?, feedKey: String): List<OlcrtcRoom> {
        val pt = decrypt(blob, feedKey) ?: return emptyList()
        return try {
            val obj = JSONObject(String(pt, Charsets.UTF_8))
            val rooms = obj.optJSONArray("olcrtcRooms") ?: return emptyList()
            parseOlcrtcRooms(rooms.toString())
        } catch (e: Throwable) {
            emptyList()
        }
    }
}
