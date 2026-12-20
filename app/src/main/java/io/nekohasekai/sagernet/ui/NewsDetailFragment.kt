package io.nekohasekai.sagernet.ui

import android.os.Bundle
import android.view.View
import android.widget.TextView
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.news.NewsFeedFetcher
import io.nekohasekai.sagernet.news.NewsItem
import io.nekohasekai.sagernet.news.NewsStore
import io.noties.markwon.Markwon
import io.noties.markwon.linkify.LinkifyPlugin
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Renders a single news item with Markwon. Item is identified by the
 * compound (feedUrl, id) key.
 *
 * On display we mark the item read locally and POST a read receipt back to
 * its source feed so the operator can see who read what.
 */
class NewsDetailFragment : ToolbarFragment(R.layout.layout_news_detail) {

    private val feedUrl: String get() = arguments?.getString(ARG_FEED_URL).orEmpty()
    private val itemId: String? get() = arguments?.getString(ARG_ID)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        toolbar.setNavigationIcon(R.drawable.baseline_arrow_back_24)
        toolbar.setNavigationOnClickListener {
            (activity as? MainActivity)?.displayFragment(NewsFragment())
        }

        val id = itemId ?: return
        val feed = feedUrl
        val item = NewsStore.find(feed, id)
        if (item == null) {
            toolbar.title = getString(R.string.news_empty)
            return
        }
        toolbar.title = item.title

        view.findViewById<TextView>(R.id.news_detail_title).text = item.title
        view.findViewById<TextView>(R.id.news_detail_meta).text = formatMeta(item)

        val bodyView = view.findViewById<TextView>(R.id.news_detail_body)
        val markwon = Markwon.builder(requireContext())
            .usePlugin(LinkifyPlugin.create())
            .build()
        markwon.setMarkdown(bodyView, item.body)

        // Mark read locally and notify the source feed.
        if (!item.read) {
            NewsStore.markRead(feed, id)
            if (feed.isNotBlank()) {
                runOnDefaultDispatcher {
                    runCatching { NewsFeedFetcher.sendReadReceipt(feed, id) }
                }
            }
        }
    }

    private fun formatMeta(item: NewsItem): String {
        val ts = TIME_FMT.format(Date(item.ts))
        val sev = when (item.severity) {
            NewsItem.Severity.CRITICAL -> getString(R.string.news_severity_critical)
            NewsItem.Severity.WARNING  -> getString(R.string.news_severity_warning)
            NewsItem.Severity.INFO     -> getString(R.string.news_severity_info)
        }
        return "$ts · $sev"
    }

    companion object {
        private const val ARG_FEED_URL = "feedUrl"
        private const val ARG_ID = "id"
        private val TIME_FMT = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

        fun create(feedUrl: String, id: String): NewsDetailFragment =
            NewsDetailFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_FEED_URL, feedUrl)
                    putString(ARG_ID, id)
                }
            }
    }
}
