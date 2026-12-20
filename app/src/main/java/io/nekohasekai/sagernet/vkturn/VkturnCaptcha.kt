package io.nekohasekai.sagernet.vkturn

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.app.NotificationCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import org.json.JSONObject
import java.net.URLDecoder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

private const val TAG = "vkturn-captcha"
private const val CAPTCHA_CHANNEL = "vkturn-captcha"

// Diagnostics go through the Go core log (simbabox.log) — readable via root —
// because :bg-process android.util.Log is stripped/suppressed in release builds.
internal fun clog(msg: String) {
    try {
        libcore.Libcore.nekoLogPrintln("[captcha-kt] $msg")
    } catch (_: Throwable) {
    }
    Log.i(TAG, msg)
}
private const val CAPTCHA_NOTIF_ID = 0x5B01
private const val FLAGGED_NOTIF_ID = 0x5B02

// A user-agent close to what the VK captcha page expects.
private const val CAPTCHA_UA =
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Mobile Safari/537.36"

/**
 * One pending captcha solve. The Go layer (libcore/vkturn) calls solve() on a
 * background thread and blocks; the WebView (offscreen for "auto", an Activity
 * for "manual") delivers the success token back through [result].
 */
class VkturnCaptchaRequest(val mode: String, val uri: String) {
    private val result = ArrayBlockingQueue<String>(1)

    @Volatile
    private var settled = false

    // Set by the manual Activity so a bridge-delivered result also closes the UI.
    @Volatile
    var onSettled: (() -> Unit)? = null

    fun deliver(value: String) {
        if (value.isEmpty()) return
        synchronized(this) {
            if (settled) return
            settled = true
        }
        result.offer(value)
        onSettled?.let { Handler(Looper.getMainLooper()).post(it) }
    }

    fun await(timeoutMs: Long): String =
        result.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: "error:timeout"
}

/**
 * VK Smart Captcha fallback solver. Registered with the Go core via
 * Libcore.setVkturnCaptchaSolver(); the Go AUTO chain calls this when its
 * built-in solver can't get a token. A human (manual mode) or VK's own JS
 * (auto mode) solves the real captcha in a WebView, so a captcha change VK makes
 * is recoverable WITHOUT shipping a new build.
 *
 * Success signal (VK 1.1.1350): the page's SDK posts events to
 * window.ReactNativeWebView.postMessage as JSON {handler, params}; success is
 * {handler:"VKCaptchaGetResult", params:{token:"..."}}. We impersonate that
 * bridge natively via addJavascriptInterface. See
 * vkturn-poc/captcha-analysis/WEBVIEW_CAPTCHA.md.
 */
object VkturnWebCaptcha : libcore.VkturnCaptchaSolver {

    private val lock = Any()

    @Volatile
    private var active: VkturnCaptchaRequest? = null

    @SuppressLint("StaticFieldLeak")
    @Volatile
    private var offscreen: WebView? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Install once at startup (bg process). */
    fun install() {
        try {
            libcore.Libcore.setVkturnCaptchaSolver(this)
            clog("captcha solver installed")
        } catch (e: Throwable) {
            clog("install failed: $e")
        }
    }

    fun current(): VkturnCaptchaRequest? = active

    /**
     * VK rejected even a human-solved captcha → the egress address is flagged by
     * VK anti-bot; another captcha is futile. Surface a clear, actionable
     * notification telling the user to rotate their address (reboot / airplane
     * mode) instead. Called from the Go auth chain (background thread).
     */
    @SuppressLint("MissingPermission")
    override fun onAddressFlagged() {
        clog("address flagged by VK — advising user to rotate IP (reboot / airplane mode)")
        try {
            val ctx = SagerNet.application
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CAPTCHA_CHANNEL,
                        ctx.getString(R.string.vkturn_captcha_channel),
                        NotificationManager.IMPORTANCE_HIGH,
                    )
                )
            }
            val text = ctx.getString(R.string.vkturn_flagged_text)
            val notif = NotificationCompat.Builder(ctx, CAPTCHA_CHANNEL)
                .setSmallIcon(R.drawable.ic_service_active)
                .setContentTitle(ctx.getString(R.string.vkturn_flagged_title))
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ERROR)
                .setAutoCancel(true)
                .build()
            nm.notify(FLAGGED_NOTIF_ID, notif)
        } catch (e: Throwable) {
            Log.w(TAG, "flagged notify failed: $e")
        }
    }

    override fun solve(mode: String?, redirectURI: String?, sessionToken: String?): String {
        val uri = redirectURI?.takeIf { it.isNotBlank() } ?: return "error:no-uri"
        val m = (mode ?: "auto").lowercase()
        val req = VkturnCaptchaRequest(m, uri)
        synchronized(lock) {
            if (active != null) return "error:busy"
            active = req
        }
        clog("solve mode=$m uri=${uri.take(80)}")
        // The WebView must reach VK directly: we're in failback, so the VPN tun
        // has no working upstream and tun-routed WebView traffic dies with
        // ERR_NAME_NOT_RESOLVED. Bind the process to the underlying physical
        // network (vk.com is whitelisted there) for the solve — the WebView
        // equivalent of the protect() the Go auth sockets already use.
        bindUnderlyingNetwork()
        return try {
            if (m == "auto") runAuto(req) else runManual(req)
        } catch (e: Throwable) {
            "error:${e.message}"
        } finally {
            unbindNetwork()
            synchronized(lock) { if (active === req) active = null }
            mainHandler.post { destroyOffscreen() }
        }
    }

    private fun cm(): ConnectivityManager =
        SagerNet.application.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private fun bindUnderlyingNetwork() {
        try {
            val cm = cm()
            val net = underlyingNetwork(cm)
            if (net == null) {
                clog("WARN no underlying non-VPN network to bind")
                return
            }
            if (Build.VERSION.SDK_INT >= 23) cm.bindProcessToNetwork(net)
            else @Suppress("DEPRECATION") ConnectivityManager.setProcessDefaultNetwork(net)
            clog("bound process to underlying network")
        } catch (e: Throwable) {
            Log.w(TAG, "bindUnderlyingNetwork failed: $e")
        }
    }

    private fun unbindNetwork() {
        try {
            if (Build.VERSION.SDK_INT >= 23) cm().bindProcessToNetwork(null)
            else @Suppress("DEPRECATION") ConnectivityManager.setProcessDefaultNetwork(null)
        } catch (_: Throwable) {
        }
    }

    private fun underlyingNetwork(cm: ConnectivityManager): Network? {
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@firstOrNull false
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    }

    // ── AUTO: offscreen WebView, no UI (VK's JS may auto-pass a checkbox) ──
    private fun runAuto(req: VkturnCaptchaRequest): String {
        mainHandler.post {
            try {
                @SuppressLint("SetJavaScriptEnabled")
                val wv = WebView(SagerNet.application)
                offscreen = wv
                setupCaptchaWebView(wv, req)
                wv.loadUrl(req.uri)
            } catch (e: Throwable) {
                req.deliver("error:${e.message}")
            }
        }
        return req.await(12_000)
    }

    private fun destroyOffscreen() {
        offscreen?.let {
            try {
                it.stopLoading()
                it.destroy()
            } catch (_: Throwable) {
            }
        }
        offscreen = null
    }

    // ── MANUAL/SELECTED: full-screen-intent notification → Activity ──
    private fun runManual(req: VkturnCaptchaRequest): String {
        val ctx = SagerNet.application
        val timeout = if (req.mode == "selected") 120_000L else 60_000L
        showCaptchaNotification(ctx)
        try {
            ctx.startActivity(
                Intent(ctx, VkturnCaptchaActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Throwable) {
            Log.w(TAG, "direct activity launch failed (will rely on notification): $e")
        }
        return try {
            req.await(timeout)
        } finally {
            cancelCaptchaNotification(ctx)
        }
    }

    @SuppressLint("MissingPermission")
    private fun showCaptchaNotification(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CAPTCHA_CHANNEL,
                    ctx.getString(R.string.vkturn_captcha_channel),
                    NotificationManager.IMPORTANCE_HIGH,
                )
            )
        }
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 23) flags = flags or PendingIntent.FLAG_IMMUTABLE
        val pi = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, VkturnCaptchaActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            flags,
        )
        val notif = NotificationCompat.Builder(ctx, CAPTCHA_CHANNEL)
            .setSmallIcon(R.drawable.ic_service_active)
            .setContentTitle(ctx.getString(R.string.vkturn_captcha_title))
            .setContentText(ctx.getString(R.string.vkturn_captcha_text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setOngoing(true)
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)
            .build()
        try {
            nm.notify(CAPTCHA_NOTIF_ID, notif)
        } catch (e: Throwable) {
            Log.w(TAG, "notify failed: $e")
        }
    }

    private fun cancelCaptchaNotification(ctx: Context) {
        try {
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(CAPTCHA_NOTIF_ID)
        } catch (_: Throwable) {
        }
    }

    // ── Shared WebView wiring: the ReactNativeWebView bridge + nav watch ──
    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    fun setupCaptchaWebView(wv: WebView, req: VkturnCaptchaRequest) {
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            userAgentString = CAPTCHA_UA
        }
        wv.addJavascriptInterface(object {
            @JavascriptInterface
            fun postMessage(json: String?) {
                if (json != null) handleBridge(req, json)
            }
        }, "ReactNativeWebView")
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                request?.url?.toString()?.let { checkUrl(req, it) }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                if (url != null) checkUrl(req, url)
                super.onPageStarted(view, url, favicon)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: android.webkit.WebResourceError?,
            ) {
                if (request?.isForMainFrame == true) {
                    clog("captcha page load error: ${error?.errorCode} ${error?.description}")
                }
                super.onReceivedError(view, request, error)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // The SDK's own VKCaptchaGetResult bridge event does not reliably
                // reach us, so capture the success token straight from the
                // captchaNotRobot.check response and deliver it ourselves. Also
                // forward any window.parent.postMessage results (the non-
                // ReactNativeWebView SDK path) to our bridge.
                view?.evaluateJavascript(
                    """(function(){
                        if (window.__sbCaptchaHook) return;
                        window.__sbCaptchaHook = true;
                        var rn = window.ReactNativeWebView;
                        function send(o){ try{ rn && rn.postMessage(JSON.stringify(o)); }catch(e){} }
                        window.addEventListener('message', function(e){
                            try{ var d=(typeof e.data==='string')?e.data:JSON.stringify(e.data); rn && rn.postMessage(d); }catch(_){}
                        }, false);
                        try {
                            var of = window.fetch;
                            window.fetch = function(){
                                var u = arguments[0]; var us = ''+((u&&u.url)||u);
                                var p = of.apply(this, arguments);
                                if (us.indexOf('captchaNotRobot.check') >= 0) {
                                    p.then(function(r){ try { r.clone().text().then(function(t){
                                        try { var j=JSON.parse(t), rp=j&&j.response;
                                            if (rp && (''+rp.status).toUpperCase()==='OK' && rp.success_token)
                                                send({handler:'VKCaptchaGetResult', params:{token:rp.success_token}});
                                        } catch(e){}
                                    }); } catch(e){} });
                                }
                                return p;
                            };
                        } catch(e){}
                    })();""".trimIndent(),
                    null,
                )
            }
        }
    }

    private fun handleBridge(req: VkturnCaptchaRequest, json: String) {
        try {
            val obj = JSONObject(json)
            when (obj.optString("handler")) {
                "VKCaptchaGetResult" -> {
                    val token = obj.optJSONObject("params")?.optString("token").orEmpty()
                    if (token.isNotEmpty()) {
                        clog("captcha solved (token len=${token.length})")
                        req.deliver(token)
                    }
                }

                "VKCaptchaCloseCaptcha" -> req.deliver("error:closed")
            }
        } catch (_: Throwable) {
        }
    }

    private fun checkUrl(req: VkturnCaptchaRequest, url: String) {
        val key = "success_token="
        val idx = url.indexOf(key)
        if (idx >= 0) {
            val raw = url.substring(idx + key.length).substringBefore('&')
            if (raw.isNotEmpty()) {
                val token = try {
                    URLDecoder.decode(raw, "UTF-8")
                } catch (_: Throwable) {
                    raw
                }
                Log.i(TAG, "nav: got success token from url")
                req.deliver(token)
            }
        }
    }
}
