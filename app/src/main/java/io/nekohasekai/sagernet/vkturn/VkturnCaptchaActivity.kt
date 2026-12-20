package io.nekohasekai.sagernet.vkturn

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.WebView
import android.widget.FrameLayout

/**
 * Visible host for the manual VK Smart Captcha solve. Runs in the :bg process
 * (same as the solver + the Go core) so it shares [VkturnWebCaptcha]'s pending
 * request directly — no IPC. Launched by a full-screen-intent notification (or a
 * direct startActivity) when the Go AUTO chain escalates to a manual solve.
 */
class VkturnCaptchaActivity : Activity() {

    private var webView: WebView? = null
    private var request: VkturnCaptchaRequest? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val req = VkturnWebCaptcha.current()
        if (req == null) {
            clog("activity onCreate: no pending request, finishing")
            finish()
            return
        }
        request = req
        clog("activity onCreate: loading captcha")
        req.onSettled = { runOnUiThread { if (!isFinishing) finish() } }

        val root = FrameLayout(this)
        val wv = WebView(this)
        webView = wv
        root.addView(wv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)

        VkturnWebCaptcha.setupCaptchaWebView(wv, req)
        wv.loadUrl(req.uri)
    }

    override fun onDestroy() {
        // If the user leaves before solving, unblock the Go caller. deliver() is a
        // no-op once a real token already arrived, so a successful solve is safe.
        clog("activity onDestroy (isFinishing=$isFinishing)")
        request?.deliver("error:cancelled")
        request?.onSettled = null
        try {
            webView?.stopLoading()
            webView?.destroy()
        } catch (_: Throwable) {
        }
        webView = null
        super.onDestroy()
    }
}
