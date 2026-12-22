package com.iptv.tv.util

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private val SHANGHAI = TimeZone.getTimeZone("Asia/Shanghai")

// SimpleDateFormat 不是线程安全的，原来每次调用新建一个（时钟叶子每秒
// 格式化就每秒分配）；改 ThreadLocal 复用，主线程/IO 线程各一份，零分配。
private fun threadLocalFmt(pattern: String, locale: Locale): ThreadLocal<SimpleDateFormat> =
    object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat(pattern, locale).apply { timeZone = SHANGHAI }
    }

private val clockFmt = threadLocalFmt("HH:mm", Locale.CHINA)
private val dateLabelFmt = threadLocalFmt("MM/dd E", Locale.CHINA)
private val dateApiFmt = threadLocalFmt("yyyy-MM-dd", Locale.US)

fun fmtClock(millis: Long): String = clockFmt.get()!!.format(Date(millis))

fun fmtDateLabel(millis: Long): String = dateLabelFmt.get()!!.format(Date(millis))

fun fmtDateApi(millis: Long): String = dateApiFmt.get()!!.format(Date(millis))

fun fmtHhMm(millis: Long): String = clockFmt.get()!!.format(Date(millis))

fun fmtDuration(millis: Long): String {
    val min = (millis / 60_000).toInt()
    return if (min < 60) "${min}分钟" else "${min / 60}小时${min % 60}分钟"
}

/** 今天 0 点（上海时区）。 */
fun startOfToday(): Long {
    val cal = Calendar.getInstance(SHANGHAI).apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
    return cal.timeInMillis
}

fun dayOffset(millis: Long, days: Int): Long = millis + days * 24L * 60 * 60 * 1000
