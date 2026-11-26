package com.bigfish.stockview.ui.chart

import com.bigfish.stockview.core.Candle
import com.bigfish.stockview.core.TrendPoint
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Rectangle2D
import javax.swing.JComponent
import javax.swing.ToolTipManager

/**
 * 自绘行情图：日K（蜡烛 + 均线 + 成交量）与分时（价格线 + 均价线 + 成交量）。
 *
 * 刻意不引入任何图表库：插件要塞进 IDEA 的类加载器，第三方依赖越少越稳。
 */
class ChartPanel : JComponent() {

    enum class Mode { DAY, TREND }

    var mode: Mode = Mode.DAY
    var candles: List<Candle> = emptyList()
    var trends: List<TrendPoint> = emptyList()
    var prevClose: Double = 0.0
    var showMA: Boolean = true
    var emptyHint: String = "暂无数据"

    private var hoverIndex: Int = -1
    private var mouseX: Int = -1
    private var mouseY: Int = -1

    private val upColor = Color(0xE1, 0x4C, 0x4C)
    private val downColor = Color(0x18, 0xA0, 0x5E)
    private val ma5Color = Color(0xE8, 0xA3, 0x3D)
    private val ma10Color = Color(0x3A, 0x7B, 0xF0)
    private val ma20Color = Color(0xB0, 0x5C, 0xE0)
    private val priceLineColor = Color(0x2F, 0x6F, 0xEB)
    private val avgLineColor = Color(0xF5, 0xA6, 0x23)
    private val gridColor = Color(0xE2, 0xE5, 0xEA)
    private val axisColor = Color(0x8A, 0x8F, 0x99)
    private val textColor = Color(0x4E, 0x53, 0x5C)

    init {
        preferredSize = Dimension(520, 280)
        isOpaque = false
        font = Font(Font.DIALOG, Font.PLAIN, 11)

        val adapter = object : MouseAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                mouseX = e.x
                mouseY = e.y
                hoverIndex = indexAt(e.x, e.y)
                repaint()
            }

            override fun mouseExited(e: MouseEvent) {
                hoverIndex = -1
                mouseX = -1
                mouseY = -1
                repaint()
            }

            override fun mouseClicked(e: MouseEvent) {
                ToolTipManager.sharedInstance().registerComponent(this@ChartPanel)
            }
        }
        addMouseListener(adapter)
        addMouseMotionListener(adapter)
    }

    override fun getToolTipText(event: MouseEvent): String? {
        val index = indexAt(event.x, event.y)
        if (index < 0) return null
        return when (mode) {
            Mode.DAY -> candles.getOrNull(index)?.let { c ->
                "${c.date}\n开 ${fmt(c.open)}  高 ${fmt(c.high)}\n低 ${fmt(c.low)}  收 ${fmt(c.close)}\n" +
                    "涨跌 ${fmt(c.changePercent)}%  量 ${fmt(c.volume)}  额 ${fmt(c.amount)}"
            }
            Mode.TREND -> trends.getOrNull(index)?.let { p ->
                "${p.time}\n价 ${fmt(p.price)}  均价 ${fmt(p.avgPrice)}\n量 ${fmt(p.volume)}  额 ${fmt(p.amount)}"
            }
        }
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g2.font = font
            g2.color = textColor

            val w = width
            val h = height
            if (w <= 40 || h <= 40) return

            val left = 6
            val right = 66
            val top = 6
            val bottom = 20
            val plotW = w - left - right
            val plotH = h - top - bottom
            val volH = (plotH * 0.22).toInt()
            val priceH = plotH - volH - 6
            if (plotW <= 10 || priceH <= 10) return

            val hasData = when (mode) {
                Mode.DAY -> candles.isNotEmpty()
                Mode.TREND -> trends.isNotEmpty()
            }
            if (!hasData) {
                g2.color = axisColor
                g2.drawString(emptyHint, left + 8, top + 18)
                return
            }

            when (mode) {
                Mode.DAY -> drawCandles(g2, left, top, plotW, priceH, volH)
                Mode.TREND -> drawTrend(g2, left, top, plotW, priceH, volH)
            }
        } finally {
            g2.dispose()
        }
    }

    // ------------------------------------------------------------------ 日K

    private fun drawCandles(g2: Graphics2D, left: Int, top: Int, plotW: Int, priceH: Int, volH: Int) {
        val data = candles
        val n = data.size
        if (n == 0) return

        val ma5 = movingAverage(data, 5)
        val ma10 = movingAverage(data, 10)
        val ma20 = movingAverage(data, 20)

        var minP = Double.MAX_VALUE
        var maxP = -Double.MAX_VALUE
        for (i in data.indices) {
            minP = minOf(minP, data[i].low)
            maxP = maxOf(maxP, data[i].high)
            listOf(ma5[i], ma10[i], ma20[i]).forEach { v ->
                if (v != null) {
                    minP = minOf(minP, v)
                    maxP = maxOf(maxP, v)
                }
            }
        }
        if (minP > maxP) return
        val span = (maxP - minP).takeIf { it > 1e-9 } ?: (maxP * 0.01).takeIf { it > 1e-9 } ?: 1.0
        minP -= span * 0.04
        maxP += span * 0.04

        val slot = plotW.toDouble() / n
        fun yOf(v: Double): Int = top + (priceH * (1 - (v - minP) / (maxP - minP))).toInt()

        // 网格与右侧价格刻度
        g2.stroke = GridStroke
        g2.color = gridColor
        for (i in 0..4) {
            val v = minP + (maxP - minP) * i / 4.0
            val y = yOf(v)
            g2.drawLine(left, y, left + plotW, y)
            g2.color = axisColor
            g2.drawString(fmt(v), left + plotW + 5, y + 4)
            g2.color = gridColor
        }

        // 蜡烛
        val bodyW = (slot * 0.62).coerceAtLeast(1.0)
        var maxVol = 0.0
        for (c in data) maxVol = maxOf(maxVol, c.volume)
        val volTop = top + priceH + 6
        for (i in data.indices) {
            val c = data[i]
            val cx = left + slot * i + slot / 2
            val color = if (c.close >= c.open) upColor else downColor
            g2.color = color
            g2.drawLine(
                (cx - 0.5).toInt(), yOf(c.high),
                (cx - 0.5).toInt(), yOf(c.low),
            )
            val yOpen = yOf(c.open)
            val yClose = yOf(c.close)
            val bodyTop = minOf(yOpen, yClose)
            val bodyH = maxOf(1, kotlin.math.abs(yClose - yOpen))
            g2.fill(Rectangle2D.Double(cx - bodyW / 2, bodyTop.toDouble(), bodyW, bodyH.toDouble()))

            if (maxVol > 0) {
                val bh = (volH * (c.volume / maxVol)).toInt()
                g2.fill(
                    Rectangle2D.Double(
                        cx - bodyW / 2, (volTop + volH - bh).toDouble(), bodyW, bh.toDouble()
                    )
                )
            }
        }

        // 均线
        if (showMA) {
            drawLine(g2, ma5, left, top, plotW, priceH, minP, maxP, ma5Color)
            drawLine(g2, ma10, left, top, plotW, priceH, minP, maxP, ma10Color)
            drawLine(g2, ma20, left, top, plotW, priceH, minP, maxP, ma20Color)
            // 图例
            var lx = left + 4f
            val ly = top + 12f
            legend(g2, lx, ly, "MA5", ma5Color); lx += 34
            legend(g2, lx, ly, "MA10", ma10Color); lx += 42
            legend(g2, lx, ly, "MA20", ma20Color)
        }

        // X 轴日期
        g2.color = axisColor
        val labelEvery = (n / 6).coerceAtLeast(1)
        for (i in 0 until n step labelEvery) {
            val cx = left + slot * i + slot / 2
            g2.drawString(data[i].date.substring(5), (cx - 18).toInt(), top + priceH + volH + 16)
        }

        drawCrosshair(g2, left, top, plotW, priceH, n) { i -> data.getOrNull(i)?.close }
    }

    // ---------------------------------------------------------------- 分时

    private fun drawTrend(g2: Graphics2D, left: Int, top: Int, plotW: Int, priceH: Int, volH: Int) {
        val data = trends
        val n = data.size
        if (n == 0) return

        val base = if (prevClose > 0) prevClose else data.firstOrNull()?.price ?: 1.0
        var maxDev = 0.0001
        for (p in data) {
            maxDev = maxOf(maxDev, kotlin.math.abs(p.price - base), kotlin.math.abs(p.avgPrice - base))
        }
        maxDev *= 1.12

        val slot = plotW.toDouble() / n
        fun yOf(v: Double): Int = top + (priceH * (1 - (v - (base - maxDev)) / (2 * maxDev))).toInt()

        // 网格（以昨收为中轴对称）
        g2.stroke = GridStroke
        for (i in 0..4) {
            val v = base - maxDev + 2 * maxDev * i / 4.0
            val y = yOf(v)
            g2.drawLine(left, y, left + plotW, y)
            g2.color = axisColor
            g2.drawString(fmt(v), left + plotW + 5, y + 4)
            g2.color = gridColor
        }
        // 昨收基准线
        g2.color = Color(0xB8, 0xBE, 0xC7)
        val baseY = yOf(base)
        g2.drawLine(left, baseY, left + plotW, baseY)

        // 价格线 + 均价线
        val pricePath = java.awt.geom.Path2D.Double()
        val avgPath = java.awt.geom.Path2D.Double()
        var maxVol = 0.0
        for (p in data) maxVol = maxOf(maxVol, p.volume)
        val volTop = top + priceH + 6
        for (i in data.indices) {
            val p = data[i]
            val x = left + slot * i + slot / 2
            val y = yOf(p.price)
            if (i == 0) {
                pricePath.moveTo(x, y.toDouble())
                avgPath.moveTo(x, yOf(p.avgPrice).toDouble())
            } else {
                pricePath.lineTo(x, y.toDouble())
                avgPath.lineTo(x, yOf(p.avgPrice).toDouble())
            }
            if (maxVol > 0) {
                val bh = (volH * (p.volume / maxVol)).toInt()
                g2.color = if (p.price >= base) upColor else downColor
                g2.fill(Rectangle2D.Double(x - (slot * 0.3).coerceAtLeast(0.5), (volTop + volH - bh).toDouble(), (slot * 0.6).coerceAtLeast(1.0), bh.toDouble()))
            }
        }
        g2.stroke = LineStroke
        g2.color = priceLineColor
        g2.draw(pricePath)
        g2.color = avgLineColor
        g2.draw(avgPath)

        // 时间轴
        g2.color = axisColor
        val labelEvery = (n / 6).coerceAtLeast(1)
        for (i in 0 until n step labelEvery) {
            val cx = left + slot * i + slot / 2
            g2.drawString(data[i].time, (cx - 16).toInt(), top + priceH + volH + 16)
        }

        drawCrosshair(g2, left, top, plotW, priceH, n) { i -> data.getOrNull(i)?.price }
    }

    // ------------------------------------------------------------- 公共部分

    private fun drawCrosshair(
        g2: Graphics2D,
        left: Int,
        top: Int,
        plotW: Int,
        priceH: Int,
        n: Int,
        priceAt: (Int) -> Double?,
    ) {
        val index = hoverIndex
        if (index < 0 || index >= n) return
        val slot = plotW.toDouble() / n
        val x = (left + slot * index + slot / 2).toInt()

        g2.stroke = DashStroke
        g2.color = Color(0x9A, 0xA1, 0xAC)
        g2.drawLine(x, top, x, top + priceH)

        val price = priceAt(index)
        if (price != null && mouseY in top..(top + priceH)) {
            g2.drawLine(left, mouseY, left + plotW, mouseY)
            g2.color = Color(0x2F, 0x6F, 0xEB)
            g2.fillRect(left + plotW + 1, mouseY - 8, 64, 16)
            g2.color = Color.WHITE
            g2.drawString(fmt(price), left + plotW + 5, mouseY + 4)
        }
    }

    private fun legend(g2: Graphics2D, x: Float, y: Float, text: String, color: Color) {
        g2.color = color
        g2.drawLine(x.toInt(), (y - 4).toInt(), (x + 12).toInt(), (y - 4).toInt())
        g2.fillRect(x.toInt(), (y - 7).toInt(), 12, 6)
        g2.color = textColor
        g2.drawString(text, (x + 16).toInt(), y.toInt())
    }

    private fun drawLine(
        g2: Graphics2D,
        values: List<Double?>,
        left: Int,
        top: Int,
        plotW: Int,
        priceH: Int,
        minP: Double,
        maxP: Double,
        color: Color,
    ) {
        val n = values.size
        if (n == 0) return
        val slot = plotW.toDouble() / n
        val path = java.awt.geom.Path2D.Double()
        var started = false
        for (i in 0 until n) {
            val v = values[i] ?: continue
            val x = left + slot * i + slot / 2
            val y = top + (priceH * (1 - (v - minP) / (maxP - minP))).toInt()
            if (!started) {
                path.moveTo(x, y.toDouble())
                started = true
            } else {
                path.lineTo(x, y.toDouble())
            }
        }
        if (!started) return
        g2.stroke = LineStroke
        g2.color = color
        g2.draw(path)
    }

    private fun movingAverage(data: List<Candle>, window: Int): List<Double?> {
        val result = ArrayList<Double?>(data.size)
        var sum = 0.0
        for (i in data.indices) {
            sum += data[i].close
            if (i >= window) sum -= data[i - window].close
            result.add(if (i >= window - 1) sum / window else null)
        }
        return result
    }

    private fun indexAt(x: Int, @Suppress("UNUSED_PARAMETER") y: Int): Int {
        val n = if (mode == Mode.DAY) candles.size else trends.size
        if (n == 0 || width <= 0) return -1
        val left = 6
        val plotW = width - left - 66
        if (plotW <= 0) return -1
        val slot = plotW.toDouble() / n
        val index = ((x - left) / slot).toInt()
        return if (index in 0 until n) index else -1
    }

    private fun fmt(v: Double): String = String.format(java.util.Locale.ROOT, "%.2f", v)

    private companion object {
        val GridStroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(2f, 3f), 0f)
        val LineStroke = BasicStroke(1.4f)
        val DashStroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(3f, 3f), 0f)
    }
}
