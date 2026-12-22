package com.iptv.tv.util

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private val SHANGHAI = TimeZone.getTimeZone("Asia/Shanghai")

fun fmtClock(millis: Long): String =
    SimpleDateFormat("HH:mm", Locale.CHINA).apply { timeZone = SHANGHAI }.format(Date(millis))

fun fmtDateLabel(millis: Long): String =
    SimpleDateFormat("MM/dd E", Locale.CHINA).apply { timeZone = SHANGHAI }.format(Date(millis))

fun fmtDateApi(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = SHANGHAI }.format(Date(millis))

fun fmtHhMm(millis: Long): String =
    SimpleDateFormat("HH:mm", Locale.CHINA).apply { timeZone = SHANGHAI }.format(Date(millis))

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
