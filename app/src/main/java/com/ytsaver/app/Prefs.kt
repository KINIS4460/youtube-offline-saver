package com.ytsaver.app

import android.content.Context
import android.content.SharedPreferences

/** 화질 값: "2160"(4K), "1440", "1080", "720", "480", "360", "audio" */
class Prefs private constructor(ctx: Context) {
    private val sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var quality: String
        get() = sp.getString("quality", "720") ?: "720"
        set(v) = sp.edit().putString("quality", v).apply()

    /** 한 번에 받을 개수. 0이면 아직 고른 적 없음 → 남은 공간에 맞춰 정해 준다 */
    var batchCount: Int
        get() = sp.getInt("batchCount", 0)
        set(v) = sp.edit().putInt("batchCount", v).apply()

    /** 와이파이에서만 받기. 모바일 데이터로 바뀌면 멈췄다가 와이파이가 되면 이어서 받는다 */
    var wifiOnly: Boolean
        get() = sp.getBoolean("wifiOnly", true)
        set(v) = sp.edit().putBoolean("wifiOnly", v).apply()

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

    // ---- 처음 쓰는 사람을 위한 안내를 봤는지 ----

    var guideDone: Boolean
        get() = sp.getBoolean("guideDone", false)
        set(v) = sp.edit().putBoolean("guideDone", v).apply()

    /** 앱을 깔기 전부터 앱 전용 폴더가 있었는지 (= 지웠다 다시 깐 휴대폰). 아직 확인하지 않았으면 null */
    var oldFolder: Boolean?
        get() = if (sp.contains("oldFolder")) sp.getBoolean("oldFolder", false) else null
        set(v) = sp.edit().putBoolean("oldFolder", v == true).apply()

    var homeCardClosed: Boolean
        get() = sp.getBoolean("homeCardClosed", false)
        set(v) = sp.edit().putBoolean("homeCardClosed", v).apply()

    var libraryTipClosed: Boolean
        get() = sp.getBoolean("libraryTipClosed", false)
        set(v) = sp.edit().putBoolean("libraryTipClosed", v).apply()

    var playerTipClosed: Boolean
        get() = sp.getBoolean("playerTipClosed", false)
        set(v) = sp.edit().putBoolean("playerTipClosed", v).apply()

    // ---- 보기(보관함·플레이어) 설정 ----

    /** 보관함 정렬: recent, old, watched, title, size, short */
    var sort: String
        get() = sp.getString("sort", "recent") ?: "recent"
        set(v) = sp.edit().putString("sort", v).apply()

    /** 영상이 끝나면 다음 영상 자동 재생 */
    var autoNext: Boolean
        get() = sp.getBoolean(AUTO_NEXT, true)
        set(v) = sp.edit().putBoolean(AUTO_NEXT, v).apply()

    /** 화면을 끄거나 앱을 나가도 영상 소리를 계속 들려주기 ([소리만] 저장한 건 설정과 상관없이 계속 나온다) */
    var keepPlaying: Boolean
        get() = sp.getBoolean("keepPlaying", false)
        set(v) = sp.edit().putBoolean("keepPlaying", v).apply()

    /** 영상 보다가 홈으로 나가면 작은 창(PiP)으로 계속 보기 */
    var autoPip: Boolean
        get() = sp.getBoolean("autoPip", true)
        set(v) = sp.edit().putBoolean("autoPip", v).apply()

    /** 다 본 영상 자동 삭제: -1 안 함, 0 바로, 1 하루 뒤, 7 일주일 뒤 */
    var autoDeleteDays: Int
        get() = sp.getInt("autoDeleteDays", -1)
        set(v) = sp.edit().putInt("autoDeleteDays", v).apply()

    var speed: Float
        get() = sp.getFloat("speed", 1f)
        set(v) = sp.edit().putFloat("speed", v).apply()

    /** 설정이 바뀔 때 알림 받기. 돌려받은 걸 들고 있어야 하고, 그만 받을 땐 unlisten */
    fun listen(onChange: (String?) -> Unit): SharedPreferences.OnSharedPreferenceChangeListener {
        val l = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> onChange(key) }
        sp.registerOnSharedPreferenceChangeListener(l)
        return l
    }

    fun unlisten(l: SharedPreferences.OnSharedPreferenceChangeListener) = sp.unregisterOnSharedPreferenceChangeListener(l)

    companion object {
        const val AUTO_NEXT = "autoNext"

        fun get(ctx: Context) = Prefs(ctx.applicationContext)

        fun qualityLabel(q: String) = when (q) {
            "audio" -> "소리만"
            "2160" -> "4K"
            "4320" -> "8K"
            else -> "${q}p"
        }

        /** 화질 설명. 숫자를 몰라도 고를 수 있게 */
        fun qualityHint(q: String) = when (q) {
            "2160" -> "가장 선명하지만 용량이 아주 커요"
            "1440" -> "아주 선명해요"
            "1080" -> "선명해요"
            "720" -> "휴대폰에서 보기 딱 좋아요 (추천)"
            "480" -> "조금 흐리지만 용량이 작아요"
            "360" -> "흐리지만 용량이 가장 작아요"
            else -> "화면 없이 소리만 받아요. 음악 들을 때 좋아요"
        }

        /** 10분 영상의 대략적인 용량: "120MB", "1.1GB" */
        fun tenMinutes(q: String): String {
            val mb = mbPerMinute(q) * 10
            return if (mb >= 1000) "%.1fGB".format(mb / 1024) else "${mb.toInt()}MB"
        }

        /** 대략적인 1분당 용량(MB) — 확인 창의 예상 용량 계산용 */
        fun mbPerMinute(q: String) = when (q) {
            "2160" -> 110.0
            "1440" -> 50.0
            "1080" -> 22.0
            "720" -> 12.0
            "480" -> 6.0
            "360" -> 4.0
            else -> 1.0
        }
    }
}
