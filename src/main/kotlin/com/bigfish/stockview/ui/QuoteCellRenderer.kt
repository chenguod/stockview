package com.bigfish.stockview.ui

import com.bigfish.stockview.core.Quote
import com.intellij.ui.JBColor
import com.intellij.util.ui.UIUtil
import java.awt.Color
import java.awt.Component
import javax.swing.JTable
import javax.swing.table.DefaultTableCellRenderer

/**
 * 自选股表格的单元格渲染器。
 *
 * 规则：**红涨绿跌**（A 股习惯）。最新价 / 涨跌幅 / 涨跌额 三列按方向上色。
 *
 * 独立成类而不是写成面板的内部类，是为了能在无头环境里直接跑回归测试
 * （这地方出过「`is JBLabel` 判断永远为 false，导致颜色一次都没设过」的 bug）。
 */
class QuoteCellRenderer(private val model: StockTableModel) : DefaultTableCellRenderer() {

    var upColor: Color = JBColor(Color(0xE1, 0x4C, 0x4C), Color(0xE1, 0x4C, 0x4C))
    var downColor: Color = JBColor(Color(0x18, 0xA0, 0x5E), Color(0x18, 0xA0, 0x5E))

    override fun getTableCellRendererComponent(
        table: JTable,
        value: Any?,
        isSelected: Boolean,
        hasFocus: Boolean,
        row: Int,
        column: Int,
    ): Component {
        val modelRow = table.convertRowIndexToModel(row)
        val modelCol = table.convertColumnIndexToModel(column)
        val quote = model.quoteAt(modelRow)
        val text = when {
            // 没行情时：代码照常显示，其余列显示 "--"（不要显示 "NaN"）
            quote == null -> {
                val raw = value
                if (raw is Double && raw.isNaN()) "--" else (raw?.toString() ?: "")
            }
            modelCol == 0 || modelCol == 1 -> value?.toString() ?: ""
            else -> StockTableModel.formatCell(quote, modelCol)
        }
        val comp = super.getTableCellRendererComponent(table, text, isSelected, hasFocus, row, column)

        // DefaultTableCellRenderer 返回的是普通 JLabel，不是 JBLabel，
        // 这里不能做 `is JBLabel` 的类型判断，否则上色与 tooltip 永远不会执行。
        comp.font = UIUtil.getLabelFont()

        // 渲染器组件是复用的：必须显式写回默认前景色，
        // 否则上一格染过的红/绿会串到下一格（尤其是选中行）。
        comp.foreground = if (isSelected) table.selectionForeground else table.foreground

        if (quote != null) {
            if (!isSelected && isDirectionColumn(modelCol)) {
                comp.foreground = when {
                    quote.changeAmount > 0 -> upColor
                    quote.changeAmount < 0 -> downColor
                    else -> comp.foreground
                }
            }
            if (modelCol == StockTableModel.COL_PRICE || modelCol == StockTableModel.COL_CHANGE_PERCENT) {
                // setToolTipText 是 JComponent 的方法，java.awt.Component 上没有
                (comp as? javax.swing.JLabel)?.toolTipText = tooltip(quote)
            }
        }
        return comp
    }

    private fun isDirectionColumn(modelCol: Int): Boolean = when (modelCol) {
        StockTableModel.COL_PRICE,
        StockTableModel.COL_CHANGE_PERCENT,
        StockTableModel.COL_CHANGE_AMOUNT -> true
        else -> false
    }

    private fun tooltip(quote: Quote): String = buildString {
        appendLine("${quote.symbol.canonical} ${quote.name}")
        appendLine("最新 ${com.bigfish.stockview.core.Format.price(quote.price)}  ${com.bigfish.stockview.core.Format.signed(quote.changeAmount)} (${com.bigfish.stockview.core.Format.percent(quote.changePercent)})")
        appendLine("开 ${com.bigfish.stockview.core.Format.price(quote.open)}  高 ${com.bigfish.stockview.core.Format.price(quote.high)}  低 ${com.bigfish.stockview.core.Format.price(quote.low)}  昨 ${com.bigfish.stockview.core.Format.price(quote.prevClose)}")
        appendLine("量 ${com.bigfish.stockview.core.Format.volume(quote.volume, quote.volumeUnit)}  额 ${com.bigfish.stockview.core.Format.amount(quote.amount)}  换手 ${quote.turnoverRate ?: "--"}")
        appendLine("PE ${quote.pe ?: "--"}  PB ${quote.pb ?: "--"}  总市值 ${com.bigfish.stockview.core.Format.marketCap(quote.totalCap)}")
        val lag = com.bigfish.stockview.core.Format.lagSeconds(quote.updateTime)
        if (lag > 180) {
            appendLine("数据源 ${quote.source.label} · 数据时间 ${com.bigfish.stockview.core.Format.time(quote.updateTime)} · ⚠ 滞后 ${lag / 60} 分钟")
        } else {
            appendLine("数据源 ${quote.source.label} · 数据时间 ${com.bigfish.stockview.core.Format.time(quote.updateTime)}")
        }
    }

    companion object {
        /**
         * 把渲染器装到表格上。
         *
         * 坑：`table.setDefaultRenderer(Any::class.java, renderer)` 在 **JBTable** 上对数值列不生效——
         * JBTable 会按列的 Class 走自己的数字渲染器，结果就是成交量显示成 `534,811`、价格不上色。
         * `TableColumn.setCellRenderer` 才是最高优先级（`JTable.getDefaultRenderer(int)` 先看它），
         * 所以这里**逐列设置**，两边都设一遍兜底。
         */
        fun install(table: JTable, model: StockTableModel) {
            val renderer = QuoteCellRenderer(model)
            for (i in 0 until table.columnModel.columnCount) {
                table.columnModel.getColumn(i).cellRenderer = renderer
            }
            table.setDefaultRenderer(Any::class.java, renderer)
        }
    }
}
