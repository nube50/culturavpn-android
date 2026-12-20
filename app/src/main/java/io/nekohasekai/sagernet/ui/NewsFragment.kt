package io.nekohasekai.sagernet.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.isGone
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.news.NewsFeedFetcher
import io.nekohasekai.sagernet.news.NewsItem
import io.nekohasekai.sagernet.news.NewsStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class NewsFragment : ToolbarFragment(R.layout.layout_news) {

    private lateinit var refresh: SwipeRefreshLayout
    private lateinit var listView: RecyclerView
    private lateinit var emptyView: TextView
    private val items = mutableListOf<NewsItem>()
    private val adapter = Adapter()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        toolbar.setTitle(R.string.menu_news)

        refresh = view.findViewById(R.id.news_refresh)
        listView = view.findViewById(R.id.news_list)
        emptyView = view.findViewById(R.id.news_empty)

        listView.layoutManager = LinearLayoutManager(requireContext())
        listView.adapter = adapter

        refresh.setOnRefreshListener { fetchAndReload() }

        reloadFromStore()
        fetchAndReload()
    }

    private fun reloadFromStore() {
        val now = System.currentTimeMillis()
        val fresh = NewsStore.load().filter { !it.isExpired(now) }
        items.clear()
        items.addAll(fresh)
        adapter.notifyDataSetChanged()
        emptyView.isGone = items.isNotEmpty()
    }

    private fun fetchAndReload() {
        val urls = DataStore.newsUrl.orEmpty()
            .lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
        if (urls.isEmpty()) {
            refresh.isRefreshing = false
            return
        }
        refresh.isRefreshing = true
        runOnDefaultDispatcher {
            for (url in urls) {
                val fresh = NewsFeedFetcher.fetchFeed(url).getOrNull() ?: continue
                NewsStore.mergeFeed(url, fresh)
            }
            onMainDispatcher {
                refresh.isRefreshing = false
                reloadFromStore()
            }
        }
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.layout_news_item, parent, false)
            return Holder(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(items[position])
        }
    }

    private inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val title: TextView = view.findViewById(R.id.news_item_title)
        private val meta: TextView = view.findViewById(R.id.news_item_meta)
        private val dot: View = view.findViewById(R.id.news_item_severity_dot)

        fun bind(item: NewsItem) {
            title.text = item.title
            title.alpha = if (item.read) 0.55f else 1.0f
            meta.text = formatMeta(item)

            val color = when (item.severity) {
                NewsItem.Severity.CRITICAL -> Color.parseColor("#FF5252")
                NewsItem.Severity.WARNING  -> Color.parseColor("#FF9800")
                NewsItem.Severity.INFO     -> Color.parseColor("#9E9E9E")
            }
            val drawable = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
            dot.background = drawable
            dot.alpha = if (item.read) 0.4f else 1.0f

            itemView.setOnClickListener {
                (activity as? MainActivity)?.displayFragment(
                    NewsDetailFragment.create(item.feedUrl, item.id)
                )
            }
        }

        private fun formatMeta(item: NewsItem): String {
            val ts = TIME_FMT.format(Date(item.ts))
            val sev = when (item.severity) {
                NewsItem.Severity.CRITICAL -> getString(R.string.news_severity_critical)
                NewsItem.Severity.WARNING  -> getString(R.string.news_severity_warning)
                NewsItem.Severity.INFO     -> getString(R.string.news_severity_info)
            }
            val feedTag = feedTag(item.feedUrl)
            val tail = if (item.read) "" else " · " + getString(R.string.news_unread)
            return if (feedTag.isEmpty()) "$ts · $sev$tail"
                   else "$ts · $sev · $feedTag$tail"
        }

        /** Show a short feed tag (last path segment without extension) so the
         *  user can tell apart items from multiple feeds. */
        private fun feedTag(feedUrl: String): String {
            if (feedUrl.isBlank()) return ""
            val path = feedUrl.substringBefore("?").substringAfter("//")
                .substringAfter("/", missingDelimiterValue = "")
            val name = path.substringAfterLast("/").substringBeforeLast(".")
            return name.takeIf { it.isNotBlank() } ?: ""
        }
    }

    companion object {
        private val TIME_FMT = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
    }
}
