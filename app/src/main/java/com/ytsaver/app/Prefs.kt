package com.ytsaver.app

import android.content.Context

/** 화질 값: "1080", "720", "480", "360", "audio" */
class Prefs private constructor(ctx: Context) {
    private val sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var quality: String
        get() = sp.getString("quality", "720") ?: "720"
        set(v) = sp.edit().putString("quality", v).apply()

    var batchCount: Int
        get() = sp.getInt("batchCount", 100)
        set(v) = sp.edit().putInt("batchCount", v).apply()

    var skipLong: Boolean
        get() = sp.getBoolean("skipLong", true)
        set(v) = sp.edit().putBoolean("skipLong", v).apply()

    /** 이미 본 영상(시청 기록·이어보기 표시·이 앱에서 연 영상)은 여러 개 저장할 때 빼기 */
    var skipWatched: Boolean
        get() = sp.getBoolean("skipWatched", true)
        set(v) = sp.edit().putBoolean("skipWatched", v).apply()

    /** 동시에 받을 개수 */
    var parallel: Int
        get() = sp.getInt("parallel", 4)
        set(v) = sp.edit().putInt("parallel", v).apply()

    var askedBattery: Boolean
        get() = sp.getBoolean("askedBattery", false)
        set(v) = sp.edit().putBoolean("askedBattery", v).apply()

    var lastEngineUpdate: Long
        get() = sp.getLong("lastEngineUpdate", 0L)
        set(v) = sp.edit().putLong("lastEngineUpdate", v).apply()

    var askedNotif: Boolean
        get() = sp.getBoolean("askedNotif", false)
        set(v) = sp.edit().putBoolean("askedNotif", v).apply()

    companion object {
        fun get(ctx: Context) = Prefs(ctx.applicationContext)

        fun qualityLabel(q: String) = when (q) {
            "audio" -> "소리만"
            else -> "${q}p"
        }

        /** 대략적인 1분당 용량(MB) — 확인 창의 예상 용량 계산용 */
        fun mbPerMinute(q: String) = when (q) {
            "1080" -> 22.0
            "720" -> 12.0
            "480" -> 6.0
            "360" -> 4.0
            else -> 1.0
        }
    }
}
