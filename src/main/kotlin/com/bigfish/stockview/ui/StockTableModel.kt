package com.bigfish.stockview.ui

import com.bigfish.stockview.core.Format
import com.bigfish.stockview.core.Quote
import com.bigfish.stockview.core.StockSymbol
import javax.swing.table.AbstractTableModel

/**
 * 自选股行情表模型。列刻意保持精简，完整指标放在下方详情区。
 */
class StockTableModel : AbstractTableModel() {

    private var symbols: List<StockSymbol> = emptyList()
    private var quotes: Map<String, Quote> = emptyMap()

    /** 已固定的 canonical 代码（名称列前会带 ★）。 */
    private var pinned: Set<String> = emptySet()

    fun setData(symbols: List<StockSymbol>, quotes: Map<String, Quote>, pinned: Set<String> = emptySet()) {
        this.symbols = symbols
        this.quotes = quotes
        this.pinned = pinned
        fireTableDataChanged()
    }

    fun symbolAt(row: Int): StockSymbol? = symbols.getOrNull(row)

    fun quoteAt(row: Int): Quote? = symbols.getOrNull(row)?.let { quotes[it.canonical] }

    override fun getRowCount(): Int = symbols.size

    override fun getColumnCount(): Int = COLUMNS.size

    override fun getColumnName(column: Int): String = COLUMNS[column].title

    override fun getColumnClass(columnIndex: Int): Class<*> = when (COLUMNS[columnIndex].type) {
        ColumnType.TEXT -> String::class.java
        ColumnType.NUMBER -> java.lang.Double::class.java
    }

    override fun isCellEditable(rowIndex: Int, columnIndex: Int): Boolean = false

    override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
        val symbol = symbols.getOrNull(rowIndex) ?: return ""
        val quote = quotes[symbol.canonical]
            // 没取到行情也要显示代码，否则整行空白，用户根本不知道是哪只标的出了问题
            ?: return when (COLUMNS[columnIndex].type) {
                ColumnType.TEXT -> when (columnIndex) {
                    0 -> symbol.canonical
                    1 -> if (symbol.canonical in pinned) "★ --" else "--"
                    else -> "--"
                }
                ColumnType.NUMBER -> Double.NaN
            }
        return when (COLUMNS[columnIndex].type) {
            ColumnType.TEXT -> when (columnIndex) {
                0 -> quote.symbol.canonical
                1 -> if (symbol.canonical in pinned) "★ ${quote.name}" else quote.name
                else -> ""
            }
            ColumnType.NUMBER -> when (columnIndex) {
                2 -> quote.price
                3 -> quote.changePercent
                4 -> quote.changeAmount
                5 -> quote.volume.toDouble()
                6 -> quote.amount
                7 -> quote.turnoverRate ?: Double.NaN
                8 -> quote.pe ?: Double.NaN
                9 -> quote.updateTime.toDouble()
                else -> Double.NaN
            }
        }
    }

    enum class ColumnType { TEXT, NUMBER }

    class Column(val title: String, val type: ColumnType, val width: Int)

    companion object {
        val COLUMNS = listOf(
            Column("代码", ColumnType.TEXT, 96),
            Column("名称", ColumnType.TEXT, 88),
            Column("最新价", ColumnType.NUMBER, 78),
            Column("涨跌幅", ColumnType.NUMBER, 78),
            Column("涨跌额", ColumnType.NUMBER, 78),
            Column("成交量", ColumnType.NUMBER, 100),
            Column("成交额", ColumnType.NUMBER, 104),
            Column("换手率", ColumnType.NUMBER, 72),
            Column("市盈率", ColumnType.NUMBER, 72),
            Column("更新", ColumnType.TEXT, 78),
        )

        /** 表格列 index -> 语义，供渲染器上色。 */
        const val COL_PRICE = 2
        const val COL_CHANGE_PERCENT = 3
        const val COL_CHANGE_AMOUNT = 4
        const val COL_VOLUME = 5
        const val COL_AMOUNT = 6
        const val COL_TURNOVER = 7
        const val COL_PE = 8
        const val COL_TIME = 9

        fun formatCell(quote: Quote, columnIndex: Int): String = when (columnIndex) {
            COL_PRICE -> Format.price(quote.price)
            COL_CHANGE_PERCENT -> Format.percent(quote.changePercent)
            COL_CHANGE_AMOUNT -> Format.signed(quote.changeAmount)
            COL_VOLUME -> Format.volume(quote.volume, quote.volumeUnit)
            COL_AMOUNT -> Format.amount(quote.amount)
            COL_TURNOVER -> quote.turnoverRate?.let { String.format("%.2f%%", it) } ?: "--"
            COL_PE -> quote.pe?.let { String.format("%.2f", it) } ?: "--"
            COL_TIME -> Format.timeWithLag(quote.updateTime)
            else -> ""
        }
    }
}
