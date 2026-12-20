package io.nekohasekai.sagernet.widget

import android.content.Context
import android.graphics.*
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.*

/**
 * Shows active routes as parallel paths: ME branches out to each route peer.
 * Each route peer leads to its own destination (e.g. Global / RU exit node).
 */
class YggdrasilRouteGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    data class PeerNode(
        val key: String,
        val uri: String,
        val label: String,
        val rxBytes: Long,
        val txBytes: Long,
        val latencyMs: Long,
        val up: Boolean,
        val onRoute: Boolean,
        val cell: Boolean = false, // link rides mobile data (twin OR cellular default network)
        val standby: Boolean = false, // deprioritized cellular twin not currently routing
        val coords: List<Long> = emptyList()
    )

    enum class ExitType { GLOBAL, RU, UNKNOWN }

    data class ExitNode(
        val label: String,
        val address: String,
        val type: ExitType,
        val rxBytes: Long,
        val txBytes: Long
    )

    private var selfAddress: String = ""
    private var peers: List<PeerNode> = emptyList()
    private var exitNodes: List<ExitNode> = emptyList()
    private var totalTraffic: Long = 0

    private val dp = context.resources.displayMetrics.density

    private val paintRouteLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val paintNodeSelf = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintNodeRoute = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.5f
    }
    private val paintText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.LEFT }
    private val paintTextSmall = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.LEFT }
    private val paintBold = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD
    }
    private val paintArrow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintNoRoute = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }
    private val paintNodeGlobal = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintNodeRu = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintNodeUnknown = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintExitLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val paintExitArrow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    // Cellular (mobile-data) links get their own color; a standby twin that
    // carries no route yet is additionally drawn dashed.
    private val paintNodeCell = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintCellLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val paintCellLineStandby = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.BUTT
    }
    private val paintCellArrow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    init {
        val isDark = (context.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        if (isDark) {
            paintNodeSelf.color = Color.parseColor("#BB86FC")
            paintNodeRoute.color = Color.parseColor("#FFB74D")
            paintRouteLine.color = Color.parseColor("#FFB74D")
            paintStroke.color = Color.parseColor("#888888")
            paintText.color = Color.parseColor("#CCCCCC")
            paintTextSmall.color = Color.parseColor("#999999")
            paintBold.color = Color.parseColor("#FFFFFF")
            paintArrow.color = Color.parseColor("#FFB74D")
            paintNoRoute.color = Color.parseColor("#666666")
            paintNodeGlobal.color = Color.parseColor("#42A5F5") // blue 🟦
            paintNodeRu.color = Color.parseColor("#FFCA28")     // yellow 🟨
            paintNodeUnknown.color = Color.parseColor("#4CAF50") // green
            paintExitLine.color = Color.parseColor("#888888")
            paintExitArrow.color = Color.parseColor("#888888")
            paintNodeCell.color = Color.parseColor("#26C6DA") // cyan — cellular
            paintCellLine.color = Color.parseColor("#26C6DA")
            paintCellLineStandby.color = Color.parseColor("#8026C6DA")
            paintCellArrow.color = Color.parseColor("#26C6DA")
        } else {
            paintNodeSelf.color = Color.parseColor("#6200EE")
            paintNodeRoute.color = Color.parseColor("#FF9800")
            paintRouteLine.color = Color.parseColor("#FF9800")
            paintStroke.color = Color.parseColor("#666666")
            paintText.color = Color.parseColor("#444444")
            paintTextSmall.color = Color.parseColor("#888888")
            paintBold.color = Color.parseColor("#222222")
            paintArrow.color = Color.parseColor("#FF9800")
            paintNoRoute.color = Color.parseColor("#AAAAAA")
            paintNodeGlobal.color = Color.parseColor("#1E88E5")
            paintNodeRu.color = Color.parseColor("#FBC02D")
            paintNodeUnknown.color = Color.parseColor("#4CAF50")
            paintExitLine.color = Color.parseColor("#999999")
            paintExitArrow.color = Color.parseColor("#999999")
            paintNodeCell.color = Color.parseColor("#00ACC1")
            paintCellLine.color = Color.parseColor("#00ACC1")
            paintCellLineStandby.color = Color.parseColor("#8000ACC1")
            paintCellArrow.color = Color.parseColor("#00ACC1")
        }
        paintCellLineStandby.pathEffect = DashPathEffect(floatArrayOf(5 * dp, 4 * dp), 0f)
    }

    fun setData(selfAddr: String, peerNodes: List<PeerNode>, exits: List<ExitNode> = emptyList()) {
        selfAddress = selfAddr
        peers = peerNodes
        exitNodes = exits
        totalTraffic = peerNodes.sumOf { it.rxBytes + it.txBytes }
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val rows = maxOf(
            peers.count { it.up && (it.onRoute || it.standby) },
            exitNodes.size,
            1
        )
        val height = ((rows * 48 + 24) * dp).toInt().coerceIn((72 * dp).toInt(), (250 * dp).toInt())
        setMeasuredDimension(width, height)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        paintText.textSize = 10 * dp
        paintTextSmall.textSize = 9 * dp
        paintBold.textSize = 11 * dp
        paintNoRoute.textSize = 11 * dp

        val nodeRadius = 8 * dp
        val selfRadius = 12 * dp
        val exitRadius = 8 * dp
        val pad = 12 * dp

        // Standby twins are shown even off-route: an idle armed backup is
        // exactly what the user wants to see (drawn dashed below).
        val routePeers = peers.filter { it.up && (it.onRoute || it.standby) }
            .sortedByDescending { it.rxBytes + it.txBytes }

        val rows = maxOf(routePeers.size, exitNodes.size, 1)
        val rowHeight = 48 * dp
        val totalH = rows * rowHeight
        val startY = (height - totalH) / 2f + rowHeight / 2f

        // 3-column layout: ME | route peers | exit nodes
        val selfX = pad + selfRadius
        val peerX = width * 0.33f
        val exitX = width * 0.7f
        val selfY = startY + (rows - 1) * rowHeight / 2f

        // Draw ME
        canvas.drawCircle(selfX, selfY, selfRadius, paintNodeSelf)
        canvas.drawCircle(selfX, selfY, selfRadius, paintStroke)
        canvas.drawText("ME", selfX, selfY + 4 * dp, paintBold.apply { textAlign = Paint.Align.CENTER })

        if (routePeers.isEmpty() && exitNodes.isEmpty()) {
            paintNoRoute.textAlign = Paint.Align.CENTER
            canvas.drawText("маршрут не определён", width / 2f, selfY + 4 * dp, paintNoRoute)
            return
        }

        // Draw route peers (middle column)
        routePeers.forEachIndexed { i, peer ->
            val py = startY + i * rowHeight
            val standby = peer.standby

            // Line ME → peer: cellular links in their own color, a standby
            // (armed but not routing) twin dashed and thinner.
            val linePaint = when {
                standby -> paintCellLineStandby.apply { strokeWidth = 1.8f * dp }
                peer.cell -> paintCellLine.apply { strokeWidth = 2.5f * dp }
                else -> paintRouteLine.apply { strokeWidth = 2.5f * dp }
            }
            canvas.drawLine(selfX + selfRadius, selfY, peerX - nodeRadius - 3 * dp, py, linePaint)
            if (!standby) {
                val arrowPaint = if (peer.cell) paintCellArrow else paintArrow
                drawArrowWith(canvas, selfX + selfRadius, selfY, peerX, py, nodeRadius + 2 * dp, arrowPaint)
            }

            // Peer node
            canvas.drawCircle(peerX, py, nodeRadius, if (peer.cell) paintNodeCell else paintNodeRoute)
            canvas.drawCircle(peerX, py, nodeRadius, paintStroke)

            // Label (ygg address suffix, 📶-prefixed for cellular): first peer
            // above the node, the rest below
            paintText.textAlign = Paint.Align.LEFT
            if (i == 0) {
                // Above the node
                canvas.drawText(peer.label, peerX - nodeRadius, py - nodeRadius - 6 * dp, paintText)
            } else {
                // Below the node
                canvas.drawText(peer.label, peerX - nodeRadius, py + nodeRadius + 14 * dp, paintText)
            }

            // % and ping in the center area between routes; a standby twin
            // shows its role instead of a 0% share
            val pct = if (totalTraffic > 0) (peer.rxBytes + peer.txBytes) * 100 / totalTraffic else 0
            val info = buildString {
                if (standby) append("резерв")
                else if (pct > 0) append("${pct}%")
                if (peer.latencyMs > 0) {
                    if (isNotEmpty()) append(" · ")
                    append("${peer.latencyMs}ms")
                }
            }
            if (info.isNotEmpty()) {
                paintTextSmall.textAlign = Paint.Align.CENTER
                val midX = (selfX + selfRadius + peerX) / 2f
                val midY = (selfY + py) / 2f
                // Draw background pill behind text for readability over orange lines
                val textWidth = paintTextSmall.measureText(info)
                val bgPad = 3 * dp
                val bgRect = RectF(
                    midX - textWidth / 2 - bgPad,
                    midY - 8 * dp,
                    midX + textWidth / 2 + bgPad,
                    midY + 5 * dp
                )
                val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor(
                        if ((context.resources.configuration.uiMode and
                            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                            android.content.res.Configuration.UI_MODE_NIGHT_YES) "#CC1E1E1E" else "#CCFAFAFA"
                    )
                }
                canvas.drawRoundRect(bgRect, 4 * dp, 4 * dp, bgPaint)
                canvas.drawText(info, midX, midY + 4 * dp, paintTextSmall)
            }
        }

        // Draw exit nodes (right column)
        exitNodes.forEachIndexed { i, exit ->
            val ey = startY + i * rowHeight

            // Line from nearest route peer (or ME) → exit
            val fromX: Float
            val fromY: Float
            if (routePeers.isNotEmpty()) {
                val closestIdx = i.coerceAtMost(routePeers.size - 1)
                fromX = peerX + nodeRadius
                fromY = startY + closestIdx * rowHeight
            } else {
                fromX = selfX + selfRadius
                fromY = selfY
            }
            paintExitLine.strokeWidth = 2 * dp
            canvas.drawLine(fromX + 3 * dp, fromY, exitX - exitRadius - 3 * dp, ey, paintExitLine)
            drawArrowWith(canvas, fromX, fromY, exitX, ey, exitRadius + 2 * dp, paintExitArrow)

            // Exit node with type-based color
            val exitPaint = when (exit.type) {
                ExitType.GLOBAL -> paintNodeGlobal
                ExitType.RU -> paintNodeRu
                ExitType.UNKNOWN -> paintNodeUnknown
            }
            canvas.drawCircle(exitX, ey, exitRadius, exitPaint)
            canvas.drawCircle(exitX, ey, exitRadius, paintStroke)

            // Label: just the second group (e.g. "4690", "bbc")
            paintText.textAlign = Paint.Align.LEFT
            canvas.drawText(exit.label, exitX + exitRadius + 6 * dp, ey + 4 * dp, paintText)
        }
    }

    private fun drawArrowWith(canvas: Canvas, fromX: Float, fromY: Float, toX: Float, toY: Float, offset: Float, paint: Paint) {
        val angle = atan2((toY - fromY).toDouble(), (toX - fromX).toDouble())
        val tipX = toX - offset * cos(angle).toFloat()
        val tipY = toY - offset * sin(angle).toFloat()
        val sz = 5 * dp
        val path = Path()
        path.moveTo(tipX, tipY)
        path.lineTo(tipX - sz * cos(angle - PI / 6).toFloat(), tipY - sz * sin(angle - PI / 6).toFloat())
        path.lineTo(tipX - sz * cos(angle + PI / 6).toFloat(), tipY - sz * sin(angle + PI / 6).toFloat())
        path.close()
        canvas.drawPath(path, paint)
    }

}
