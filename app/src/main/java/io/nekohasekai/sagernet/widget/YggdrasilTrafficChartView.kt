package io.nekohasekai.sagernet.widget

import android.content.Context
import android.graphics.*
import android.text.format.Formatter
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/**
 * Custom View that renders a rolling RX/TX traffic chart.
 * Shows the last N data points as a filled area chart.
 */
class YggdrasilTrafficChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    data class DataPoint(
        val timestampMs: Long,
        val rxRate: Long, // bytes per second
        val txRate: Long, // bytes per second
        val cellRxRate: Long = 0, // of which over the cellular uplink
        val cellTxRate: Long = 0
    )

    private val dataPoints = ArrayDeque<DataPoint>(MAX_POINTS)
    private var maxRate: Long = 1024 // minimum scale 1 KB/s
    private var currentRxRate: Long = 0
    private var currentTxRate: Long = 0
    private var currentCellRxRate: Long = 0
    private var currentCellTxRate: Long = 0
    private var peakRxRate: Long = 0
    private var peakTxRate: Long = 0

    private val dp = context.resources.displayMetrics.density

    private val paintRxFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintTxFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintRxLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * context.resources.displayMetrics.density
    }
    private val paintTxLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * context.resources.displayMetrics.density
    }
    private val paintGrid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        pathEffect = DashPathEffect(floatArrayOf(4f * context.resources.displayMetrics.density, 4f * context.resources.displayMetrics.density), 0f)
    }
    private val paintLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
    }
    private val paintStats = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.DEFAULT_BOLD
    }
    // Cellular-uplink share (links riding mobile data): dashed lines in their
    // own warm colors (amber ↓ / deep orange ↑) so the mobile share is
    // distinguishable from the local rx/tx at a glance; drawn only when the
    // window saw cellular bytes.
    private fun dashedLinePaint() = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * context.resources.displayMetrics.density
        pathEffect = DashPathEffect(floatArrayOf(
            5f * context.resources.displayMetrics.density,
            4f * context.resources.displayMetrics.density
        ), 0f)
    }
    private val paintCellRxLine = dashedLinePaint()
    private val paintCellTxLine = dashedLinePaint()

    init {
        applyThemeColors()
    }

    private fun applyThemeColors() {
        val isDark = (context.resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES

        if (isDark) {
            paintRxFill.color = Color.parseColor("#3303DAC5") // teal semi-transparent
            paintTxFill.color = Color.parseColor("#33BB86FC") // purple semi-transparent
            paintRxLine.color = Color.parseColor("#03DAC5")
            paintTxLine.color = Color.parseColor("#BB86FC")
            paintGrid.color = Color.parseColor("#333333")
            paintLabel.color = Color.parseColor("#888888")
            paintStats.color = Color.parseColor("#AAAAAA")
            paintCellRxLine.color = Color.parseColor("#FFB300") // amber — 📶↓
            paintCellTxLine.color = Color.parseColor("#FF7043") // deep orange — 📶↑
        } else {
            paintRxFill.color = Color.parseColor("#3303DAC5")
            paintTxFill.color = Color.parseColor("#336200EE")
            paintRxLine.color = Color.parseColor("#00897B")
            paintTxLine.color = Color.parseColor("#5C6BC0")
            paintGrid.color = Color.parseColor("#EEEEEE")
            paintLabel.color = Color.parseColor("#999999")
            paintStats.color = Color.parseColor("#666666")
            paintCellRxLine.color = Color.parseColor("#FB8C00")
            paintCellTxLine.color = Color.parseColor("#E64A19")
        }
    }

    fun addDataPoint(rxRate: Long, txRate: Long, cellRxRate: Long = 0, cellTxRate: Long = 0) {
        val now = System.currentTimeMillis()
        dataPoints.addLast(DataPoint(now, rxRate, txRate, cellRxRate, cellTxRate))
        while (dataPoints.size > MAX_POINTS) dataPoints.removeFirst()

        currentRxRate = rxRate
        currentTxRate = txRate
        currentCellRxRate = cellRxRate
        currentCellTxRate = cellTxRate
        peakRxRate = max(peakRxRate, rxRate)
        peakTxRate = max(peakTxRate, txRate)

        // Dynamic scale with some headroom
        maxRate = max(1024L, (dataPoints.maxOf { maxOf(it.rxRate, it.txRate, it.cellRxRate, it.cellTxRate) } * 1.2).toLong())

        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = (120 * dp).toInt().coerceAtMost(
            MeasureSpec.getSize(heightMeasureSpec).takeIf { it > 0 } ?: (120 * dp).toInt()
        )
        setMeasuredDimension(width, height)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val leftMargin = 72 * dp  // space for Y-axis labels
        val rightMargin = 8 * dp
        val topMargin = 28 * dp
        val bottomMargin = 16 * dp
        val chartLeft = leftMargin
        val chartRight = width - rightMargin
        val chartTop = topMargin
        val chartBottom = height - bottomMargin
        val chartWidth = chartRight - chartLeft
        val chartHeight = chartBottom - chartTop

        paintLabel.textSize = 9 * dp
        paintStats.textSize = 10 * dp

        // Was cellular traffic seen in the visible window? (Standby uplink at
        // rest = 0 → the extra series and readouts stay hidden.)
        val hasCell = dataPoints.any { it.cellRxRate + it.cellTxRate > 0 }

        // Readouts (no legend — the colors and the 📶 glyph carry it). Each
        // value sits in a fixed-width slot measured from a worst-case template
        // and right-aligned within it, so changing digits never shift anything.
        // Left→right: ↑ ↓ [📶↑ 📶↓].
        val readoutY = 14 * dp
        val slotW = paintStats.measureText("📶↑888,88 МБ/s") + 6 * dp
        val readouts = mutableListOf(
            "↑${Formatter.formatFileSize(context, currentTxRate)}/s" to paintTxLine.color,
            "↓${Formatter.formatFileSize(context, currentRxRate)}/s" to paintRxLine.color,
        )
        if (hasCell) {
            readouts += "📶↑${Formatter.formatFileSize(context, currentCellTxRate)}/s" to paintCellTxLine.color
            readouts += "📶↓${Formatter.formatFileSize(context, currentCellRxRate)}/s" to paintCellRxLine.color
        }
        readouts.forEachIndexed { i, (text, color) ->
            paintStats.color = color
            canvas.drawText(text, chartRight - (readouts.size - 1 - i) * slotW, readoutY, paintStats)
        }

        // Grid lines (3 horizontal)
        for (i in 0..2) {
            val y = chartTop + chartHeight * i / 3f
            canvas.drawLine(chartLeft, y, chartRight, y, paintGrid)
            // Scale labels
            val rate = maxRate * (3 - i) / 3
            canvas.drawText(
                Formatter.formatFileSize(context, rate) + "/s",
                leftMargin - 4 * dp, y + 4 * dp, paintLabel.apply { textAlign = Paint.Align.RIGHT }
            )
        }
        canvas.drawLine(chartLeft, chartBottom, chartRight, chartBottom, paintGrid)

        if (dataPoints.size < 2) return

        // Draw filled areas
        val points = dataPoints.toList()
        val stepX = chartWidth / (MAX_POINTS - 1).toFloat()
        val startOffset = MAX_POINTS - points.size

        // RX area
        val rxPath = Path()
        rxPath.moveTo(chartLeft + startOffset * stepX, chartBottom)
        points.forEachIndexed { i, dp ->
            val x = chartLeft + (startOffset + i) * stepX
            val y = chartBottom - (dp.rxRate.toFloat() / maxRate) * chartHeight
            rxPath.lineTo(x, y.coerceIn(chartTop, chartBottom))
        }
        rxPath.lineTo(chartLeft + (startOffset + points.size - 1) * stepX, chartBottom)
        rxPath.close()
        canvas.drawPath(rxPath, paintRxFill)

        // TX area
        val txPath = Path()
        txPath.moveTo(chartLeft + startOffset * stepX, chartBottom)
        points.forEachIndexed { i, dp ->
            val x = chartLeft + (startOffset + i) * stepX
            val y = chartBottom - (dp.txRate.toFloat() / maxRate) * chartHeight
            txPath.lineTo(x, y.coerceIn(chartTop, chartBottom))
        }
        txPath.lineTo(chartLeft + (startOffset + points.size - 1) * stepX, chartBottom)
        txPath.close()
        canvas.drawPath(txPath, paintTxFill)

        // RX line
        val rxLinePath = Path()
        points.forEachIndexed { i, dp ->
            val x = chartLeft + (startOffset + i) * stepX
            val y = chartBottom - (dp.rxRate.toFloat() / maxRate) * chartHeight
            if (i == 0) rxLinePath.moveTo(x, y.coerceIn(chartTop, chartBottom))
            else rxLinePath.lineTo(x, y.coerceIn(chartTop, chartBottom))
        }
        canvas.drawPath(rxLinePath, paintRxLine)

        // TX line
        val txLinePath = Path()
        points.forEachIndexed { i, dp ->
            val x = chartLeft + (startOffset + i) * stepX
            val y = chartBottom - (dp.txRate.toFloat() / maxRate) * chartHeight
            if (i == 0) txLinePath.moveTo(x, y.coerceIn(chartTop, chartBottom))
            else txLinePath.lineTo(x, y.coerceIn(chartTop, chartBottom))
        }
        canvas.drawPath(txLinePath, paintTxLine)

        // Cellular-uplink lines (dashed, no fill): the "of which over mobile
        // data" share per direction, in the matching direction color
        if (hasCell) {
            val cellRxPath = Path()
            val cellTxPath = Path()
            points.forEachIndexed { i, dp ->
                val x = chartLeft + (startOffset + i) * stepX
                val yRx = chartBottom - (dp.cellRxRate.toFloat() / maxRate) * chartHeight
                val yTx = chartBottom - (dp.cellTxRate.toFloat() / maxRate) * chartHeight
                if (i == 0) {
                    cellRxPath.moveTo(x, yRx.coerceIn(chartTop, chartBottom))
                    cellTxPath.moveTo(x, yTx.coerceIn(chartTop, chartBottom))
                } else {
                    cellRxPath.lineTo(x, yRx.coerceIn(chartTop, chartBottom))
                    cellTxPath.lineTo(x, yTx.coerceIn(chartTop, chartBottom))
                }
            }
            canvas.drawPath(cellRxPath, paintCellRxLine)
            canvas.drawPath(cellTxPath, paintCellTxLine)
        }
    }

    companion object {
        const val MAX_POINTS = 300 // 5 minutes at 1-second intervals
    }
}
