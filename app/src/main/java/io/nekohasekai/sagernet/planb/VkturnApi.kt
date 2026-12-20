package io.nekohasekai.sagernet.planb

import io.nekohasekai.sagernet.ktx.Logs
import java.lang.reflect.Method

/**
 * Reflection-optional bridge to the vkturn gomobile symbols that the coordinator
 * drives but that may not yet be present in the bundled libcore.aar (they land with
 * the vkturn "B" refactor + the joint aar rebuild). Calling them before the new aar
 * is built is a safe no-op, so the coordinator compiles and runs against the current
 * (stale) aar and lights up the moment the joint aar ships. Mirrors the existing
 * reflection pattern in TrafficLooper (isVkturnActive).
 *
 * Methods are resolved ONCE (cached, including "absent") so the per-tick coordinator
 * calls don't repeatedly throw/log. Once the joint aar lands these can be converted to
 * typed `Libcore.*` calls.
 */
object VkturnApi {

    private val libcore: Class<*>? = try {
        Class.forName("libcore.Libcore")
    } catch (_: Throwable) {
        null
    }

    private fun resolve(name: String, vararg params: Class<*>): Method? = try {
        libcore?.getMethod(name, *params)?.also { Logs.d("VkturnApi: $name resolved") }
    } catch (_: Throwable) {
        Logs.d("VkturnApi: $name unavailable (pre-B aar) — no-op until joint rebuild")
        null
    }

    private val setLastResortM: Method? by lazy {
        resolve("setVkturnLastResort", Boolean::class.javaPrimitiveType!!)
    }
    private val resetLockoutM: Method? by lazy { resolve("resetVkturnCaptchaLockout") }
    private val resetBackoffM: Method? by lazy { resolve("resetVkturnCaptchaBackoff") }

    private val tunnelStateM: Method? by lazy {
        try {
            Class.forName("libcore.VkturnTunnel").getMethod("state")
                .also { Logs.d("VkturnApi: VkturnTunnel.state resolved") }
        } catch (_: Throwable) {
            Logs.d("VkturnApi: VkturnTunnel.state unavailable (pre-B aar)")
            null
        }
    }

    /**
     * Tell vkturn whether it is currently the only way online. While false, vkturn must
     * NOT escalate to a human WebView captcha (the auto solver keeps trying silently).
     * Default on the Go side is true, so not calling this leaves today's behavior.
     */
    fun setLastResort(v: Boolean) {
        try {
            setLastResortM?.invoke(null, v)
        } catch (_: Throwable) {
        }
    }

    /**
     * Clear the VK captcha lockout/backoff so a network-change retry works without an
     * app restart. Call from the ConnectivityManager network-change callback.
     */
    fun resetCaptchaLockout() {
        try {
            resetLockoutM?.invoke(null)
        } catch (_: Throwable) {
        }
    }

    /**
     * Clear ONLY the captcha lockout/backoff — keep the sticky flagged-egress verdict.
     * This is the network-change reset: a fresh IP still gets an immediate auto-solver
     * retry, but a flapping network / operator switch no longer re-arms the futile human
     * captcha (the flag clears only on a real creds success). Falls back to the full
     * reset on a pre-sticky aar so behavior degrades safely.
     */
    fun resetCaptchaBackoff() {
        try {
            (resetBackoffM ?: resetLockoutM)?.invoke(null)
        } catch (_: Throwable) {
        }
    }

    /**
     * Read a VkturnTunnel's State() → "carrying"|"bootstrapping"|"flagged"|"down".
     * Returns null if the symbol isn't in the current aar yet (pre-B) — the caller then
     * falls back to inferring state from whether the peer was added.
     */
    fun tunnelState(tunnel: Any?): String? {
        if (tunnel == null) return null
        return try {
            tunnelStateM?.invoke(tunnel) as? String
        } catch (_: Throwable) {
            null
        }
    }
}
