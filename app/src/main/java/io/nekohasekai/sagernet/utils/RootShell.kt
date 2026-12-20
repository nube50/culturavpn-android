package io.nekohasekai.sagernet.utils

/**
 * Tiny helper for one-shot ``su -c`` executions. Used by features that
 * occasionally need root (multicast tun fix, always-on adbd) without
 * pulling in libsu or shell-of-shells.
 *
 * Each call spawns a fresh ``su`` process — fine for the rare-toggle
 * surface area we use this for. For interactive or high-throughput use
 * cases, switch to a long-lived shell.
 */
object RootShell {

    private val SU_PATHS = listOf("su", "/system/bin/su", "/system/xbin/su", "/sbin/su")

    /** True if we can execute ``id`` as root via any reachable ``su`` binary. */
    fun isAvailable(): Boolean {
        return exec("id").let { (rc, out) -> rc == 0 && out.contains("uid=0") }
    }

    /**
     * Run ``cmd`` as root. Returns ``(exitCode, combinedStdoutStderr)``.
     * Exit code is ``-1`` if no ``su`` could be invoked at all.
     */
    fun exec(cmd: String): Pair<Int, String> {
        for (suPath in SU_PATHS) {
            try {
                val p = ProcessBuilder(suPath, "-c", cmd)
                    .redirectErrorStream(true)
                    .start()
                val out = p.inputStream.bufferedReader().readText()
                return Pair(p.waitFor(), out)
            } catch (_: Exception) {}
        }
        // PATH may resolve ``su`` only inside an interactive shell.
        return try {
            val p = ProcessBuilder("sh", "-c", "su -c " + shellQuote(cmd))
                .redirectErrorStream(true)
                .start()
            val out = p.inputStream.bufferedReader().readText()
            Pair(p.waitFor(), out)
        } catch (e: Exception) {
            Pair(-1, e.message ?: "exec failed")
        }
    }

    private fun shellQuote(s: String): String =
        "'" + s.replace("'", "'\\''") + "'"
}
