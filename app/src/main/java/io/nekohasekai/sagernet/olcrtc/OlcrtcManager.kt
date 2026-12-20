package io.nekohasekai.sagernet.olcrtc

import android.util.Log
import io.nekohasekai.sagernet.SagerNet
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Drives the olcrtc Plan-B exit by exec'ing the bundled helper binary
 * (jniLibs/<abi>/libolcrtc.so → nativeLibraryDir). It runs as a SEPARATE process
 * because two gomobile runtimes (libcore.aar + an olcrtc aar) can't coexist in
 * one process. The helper opens a local SOCKS5 and prints "READY <addr>"; Plan B
 * wires that as a sing-box SOCKS outbound. olcrtc runs IN PARALLEL with VK-TURN.
 *
 * Multi-slot: helpers are keyed by their local bind address, so the seamless
 * rotation "bridge" can run a SECOND helper (a different room on a different
 * port) that overlaps the primary — make-before-break, no carry gap on the
 * primary's ~60s room death. Each slot is started/stopped independently; the
 * no-arg [stop]/[isActive] overloads operate on ALL slots (used by teardown and
 * by the legacy single-slot caller).
 */
object OlcrtcManager {

    private const val TAG = "olcrtc"

    /** One running helper process plus the last endpoint / exit class it reported. */
    private class Slot(
        @Volatile var process: Process? = null,
        @Volatile var endpoint: String? = null,
        @Volatile var exitClass: String? = null,
    )

    // Keyed by localAddr (host:port). The port distinguishes the primary from the
    // bridge, so both can be alive at once without clobbering each other.
    private val slots = ConcurrentHashMap<String, Slot>()

    /** Endpoint of the most recently started slot (diagnostic). */
    @Volatile
    var currentEndpoint: String? = null
        private set

    /**
     * Machine-classifiable reason for the most recent FAILED start on [localAddr]
     * (the helper's last stderr line, "EXIT_CLASS=ROOM_DEAD|TRANSIENT"). Read by
     * the caller right after a start()==null return for the SAME localAddr; the
     * value is published via a happens-before guarantee before the null return.
     * Null = no marker (older helper, hang/timeout, or a clean exit).
     */
    fun lastExitClass(localAddr: String): String? = slots[localAddr]?.exitClass

    private fun binaryPath(): String =
        File(SagerNet.application.applicationInfo.nativeLibraryDir, "libolcrtc.so").absolutePath

    /**
     * Start a tunnel for [room] with SOCKS5 (or, when [peer], a raw ygg peer
     * endpoint) bound at [localAddr]; returns the local endpoint sing-box/ygg
     * should dial, or null on failure. Only the slot on THIS localAddr is
     * (gracefully) stopped first — other slots keep running. [onExit] fires when
     * this helper exits (room died) so Plan B can rotate.
     *
     * When [protect] is true (VPN/tun mode), the helper is told to bounce each of
     * its sockets through the box's `protect_path` unix socket (SCM_RIGHTS →
     * VpnService.protect), exactly like Mieru — otherwise the tun would capture
     * them into the dead ygg. This requires the box's protect server to be up
     * (tun running), so callers MUST pass false in SOCKS-only mode, where the
     * server is absent and a failed protect would close every socket. The helper
     * is launched with the same working dir the box chdir'd into
     * (noBackupFilesDir) so the relative `protect_path` resolves to one socket,
     * and SSL_CERT_DIR points at the Android system CA store (the GOOS=linux
     * binary has no built-in roots).
     */
    @Synchronized
    fun start(
        room: OlcrtcRoom,
        localAddr: String,
        dns: String,
        protect: Boolean,
        peer: Boolean,
        onExit: (String) -> Unit,
    ): String? {
        // Graceful: if we're rotating away from a live helper on THIS slot, let it
        // flush CONTROL_CLOSE so the holder frees the old peer fast instead of
        // waiting out its ~40s miss window. A dead/failed helper has already
        // exited → no wait.
        stop(localAddr, graceful = true)
        val slot = slots.getOrPut(localAddr) { Slot() }
        slot.exitClass = null
        val bin = binaryPath()
        if (!File(bin).canExecute()) {
            Log.w(TAG, "helper missing/not executable: $bin")
            return null
        }
        val cmd = mutableListOf(
            bin,
            "-carrier", room.service,
            "-room", room.roomId,
            "-key", room.key,
            "-transport", room.transport,
            "-local", localAddr,
        )
        if (dns.isNotBlank()) {
            cmd += "-dns"; cmd += dns
        }
        if (protect) {
            cmd += "-protect-path"; cmd += "protect_path"
        }
        // Peer mode: -local becomes a raw tcp ygg peer endpoint (no SOCKS), the
        // helper prints "READY peer tcp://<addr>"; the caller AddPeers that into ygg.
        if (peer) {
            cmd += "-peer"
        }
        return try {
            val pb = ProcessBuilder(cmd)
            // Same cwd the box process chdir'd into (cachePath/../no_backup), so the
            // relative `protect_path` socket resolves to the box's protect server.
            pb.directory(SagerNet.application.noBackupFilesDir)
            // Android keeps system CA roots here in hashed-name format; the static
            // linux helper finds none otherwise and TLS to carrier APIs fails.
            pb.environment()["SSL_CERT_DIR"] = "/system/etc/security/cacerts"
            val p = pb.start()
            slot.process = p
            val ready = CountDownLatch(1)
            val ep = AtomicReference<String?>()
            // Set by the exit thread (from the helper's stderr) BEFORE it counts down
            // `ready`, so the start() thread reads it with a happens-before guarantee.
            val exitClass = AtomicReference<String?>()

            Thread {
                try {
                    p.inputStream.bufferedReader().forEachLine { line ->
                        Log.i(TAG, "helper[$localAddr]: $line")
                        // Peer mode: "READY peer tcp://127.0.0.1:<port>" (an ygg peer
                        // URL to AddPeer). SOCKS mode: "READY <host:port>".
                        when {
                            line.startsWith("READY peer ") -> {
                                ep.set(line.removePrefix("READY peer ").trim())
                                ready.countDown()
                            }
                            line.startsWith("READY ") -> {
                                ep.set(line.removePrefix("READY ").trim())
                                ready.countDown()
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true; name = "olcrtc-out"; start() }

            Thread {
                val err = try {
                    p.errorStream.bufferedReader().readText()
                } catch (_: Throwable) {
                    ""
                }
                try {
                    p.waitFor()
                } catch (_: Throwable) {
                }
                // The helper prints its exit class as the LAST stderr line. Parse it
                // from the FULL stderr (the marker sits past the 200-char log trim) and
                // publish BEFORE the latch so a null start() sees this exit's value.
                exitClass.set(
                    err.lineSequence()
                        .lastOrNull { it.startsWith("EXIT_CLASS=") }
                        ?.removePrefix("EXIT_CLASS=")?.trim(),
                )
                ready.countDown() // unblock start() if it died before READY
                if (slot.process === p) {
                    slot.process = null
                    slot.endpoint = null
                    Log.i(TAG, "helper[$localAddr] exited: ${err.take(200)}")
                    onExit(err.take(200))
                }
            }.apply { isDaemon = true; name = "olcrtc-wait"; start() }

            if (!ready.await(30, TimeUnit.SECONDS) || ep.get() == null) {
                // Publish this attempt's exit class for the caller's blacklist decision
                // (null on a real timeout — the exit thread hasn't classified anything).
                slot.exitClass = exitClass.get()
                Log.w(TAG, "no READY from helper[$localAddr] within timeout (exit_class=${slot.exitClass})")
                stop(localAddr)
                return null
            }
            slot.endpoint = ep.get()
            currentEndpoint = ep.get()
            Log.i(TAG, "olcrtc exit up at ${slot.endpoint} via ${room.service}/${room.roomId} ($localAddr)")
            slot.endpoint
        } catch (e: Throwable) {
            Log.w(TAG, "start[$localAddr] failed: $e")
            stop(localAddr)
            null
        }
    }

    /**
     * Kill the helper on [localAddr]. [graceful] = give the SIGTERM'd helper ~1.5s
     * to flush its CONTROL_CLOSE to the holder, so the holder frees this peer in
     * ~1s instead of its ~40s miss window. Use it only when rotating away from a
     * possibly-healthy room (a dead/failed helper has already exited → waitFor
     * returns at once, no penalty). Default false for fast teardown.
     */
    @Synchronized
    fun stop(localAddr: String, graceful: Boolean = false) {
        val slot = slots[localAddr] ?: return
        val p = slot.process
        try {
            p?.destroy() // SIGTERM → the helper's graceful path sends CONTROL_CLOSE
            if (graceful && p != null && !p.waitFor(1500, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly()
            }
        } catch (_: Throwable) {
        }
        slot.process = null
        slot.endpoint = null
    }

    /** Stop every slot. Used by full teardown (recovery / service stop) and the
     * legacy single-slot caller. */
    @Synchronized
    fun stop(graceful: Boolean = false) {
        for (addr in slots.keys.toList()) stop(addr, graceful)
        currentEndpoint = null
    }

    /** True if the helper on [localAddr] is alive. */
    fun isActive(localAddr: String): Boolean = slots[localAddr]?.process?.isAlive == true

    /** True if ANY slot's helper is alive. */
    fun isActive(): Boolean = slots.values.any { it.process?.isAlive == true }
}
