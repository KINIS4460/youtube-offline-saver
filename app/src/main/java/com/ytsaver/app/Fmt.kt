package com.ytsaver.app

import android.content.Context
import android.text.format.Formatter
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** 화면에 보여 줄 글자 만들기 */
object Fmt {
    /** 201000 → "3:21", 3723000 → "1:02:03" */
    fun clock(ms: Long): String {
        val s = ms.coerceAtLeast(0) / 1000
        return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }

    /** 남은 시간을 짧게: "45초", "12분", "1시간 20분" */
    fun left(ms: Long): String {
        val s = ms.coerceAtLeast(0) / 1000
        val m = (s + 30) / 60
        return when {
            s < 60 -> "${s}초"
            m < 60 -> "${m}분"
            m % 60 == 0L -> "${m / 60}시간"
            else -> "${m / 60}시간 ${m % 60}분"
        }
    }

    fun size(ctx: Context, bytes: Long): String = Formatter.formatShortFileSize(ctx, bytes)

    /** 1.0 → "1배속", 1.25 → "1.25배속" */
    fun speed(v: Float): String = String.format(Locale.US, "%.2f", v).trimEnd('0').trimEnd('.') + "배속"

    fun ago(time: Long): String {
        val min = (System.currentTimeMillis() - time) / 60_000
        return when {
            min < 1 -> "방금"
            min < 60 -> "${min}분 전"
            min < 60 * 24 -> "${min / 60}시간 전"
            min < 60 * 24 * 7 -> "${min / (60 * 24)}일 전"
            else -> SimpleDateFormat("yyyy. M. d.", Locale.KOREAN).format(Date(time))
        }
    }

    fun time(t: Long): String = SimpleDateFormat("a h:mm", Locale.KOREAN).format(Date(t))

    /** 오늘 / 어제 / 12월 13일 일요일 / 2025년 3월 2일 */
    fun day(t: Long): String {
        val now = Calendar.getInstance()
        val c = Calendar.getInstance().apply { timeInMillis = t }
        fun same(a: Calendar, b: Calendar) =
            a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
        if (same(c, now)) return "오늘"
        if (same(c, Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) })) return "어제"
        val pattern = if (c.get(Calendar.YEAR) == now.get(Calendar.YEAR)) "M월 d일 EEEE" else "yyyy년 M월 d일"
        return SimpleDateFormat(pattern, Locale.KOREAN).format(Date(t))
    }
}
