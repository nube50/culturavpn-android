package io.nekohasekai.sagernet.ui

import android.os.Bundle
import android.view.View
import android.webkit.WebView
import io.nekohasekai.sagernet.R
import java.util.Locale

class DonateFragment : ToolbarFragment(R.layout.layout_help) {

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        toolbar.setTitle(R.string.menu_donate)

        val webView = view.findViewById<WebView>(R.id.help_webview)
        webView.settings.apply {
            javaScriptEnabled = true // needed for copy button
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                isAlgorithmicDarkeningAllowed = false
            }
        }
        webView.setBackgroundColor(0)
        val asset = if (Locale.getDefault().language == "ru") "donate.html" else "donate_en.html"
        webView.loadUrl("file:///android_asset/$asset")
    }
}
