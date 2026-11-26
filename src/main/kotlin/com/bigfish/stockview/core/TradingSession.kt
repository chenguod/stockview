package com.bigfish.stockview.core

import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 交易时段判断（北京时间）。
 *
 * 只按工作日 + 交易小时判断，不含法定节假日；节假日由行情时间戳陈旧兜底判断。
 */
object TradingSession {

    private val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

    fun now(): LocalDateTime = LocalDateTime.now(ZONE)

    /** A股交易时段 09:30-15:00（含午休），港股 09:30-16:00。 */
    fun isTradingNow(): Boolean {
        val now = now()
        if (now.dayOfWeek == DayOfWeek.SATURDAY || now.dayOfWeek == DayOfWeek.SUNDAY) return false
        val minute = now.hour * 60 + now.minute
        val open = 9 * 60 + 30
        val close = 15 * 60
        return minute in open until close
    }

    /** 距离下一个开盘的粗略判断，用于状态栏提示。 */
    fun marketStatusLabel(): String {
        val now = now()
        if (now.dayOfWeek == DayOfWeek.SATURDAY || now.dayOfWeek == DayOfWeek.SUNDAY) return "休市"
        val minute = now.hour * 60 + now.minute
        return when {
            minute < 9 * 60 + 15 -> "盘前"
            minute < 9 * 60 + 30 -> "集合竞价"
            minute < 11 * 60 + 30 -> "早盘"
            minute < 13 * 60 -> "午间休市"
            minute < 15 * 60 -> "午盘"
            minute < 16 * 60 -> "港股尾盘"
            else -> "已收盘"
        }
    }
}
