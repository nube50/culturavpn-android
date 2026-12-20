package io.nekohasekai.sagernet.ui

import android.os.Bundle
import android.view.View
import android.webkit.WebView
import io.nekohasekai.sagernet.R
import java.util.Locale

class HelpFragment : ToolbarFragment(R.layout.layout_help) {

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        toolbar.setTitle(R.string.menu_help)

        val webView = view.findViewById<WebView>(R.id.help_webview)
        webView.settings.apply {
            javaScriptEnabled = false
            // Support dark mode via CSS prefers-color-scheme
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                isAlgorithmicDarkeningAllowed = false // we handle dark mode in CSS
            }
        }
        webView.setBackgroundColor(0)
        // help.html is Russian; fall back to the English copy for every other
        // locale (asset bundle doesn't ship one file per language).
        val asset = if (Locale.getDefault().language == "ru") "help.html" else "help_en.html"
        webView.loadUrl("file:///android_asset/$asset")
    }
}
