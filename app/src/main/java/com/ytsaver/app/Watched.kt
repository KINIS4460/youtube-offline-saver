package com.ytsaver.app

import android.content.Context
import android.content.SharedPreferences

/**
 * 이 앱 안 유튜브에서 열어 본 영상 기록 (로그인 안 했거나 유튜브 시청 기록이 꺼져 있어도 "본 영상"을 알 수 있게).
 * 최근 5000개까지 기억한다.
 */
object Watched {
    private const val MAX = 5000
    private var sp: SharedPreferences? = null
    private val ids = LinkedHashSet<String>()

    @Synchronized
    fun load(ctx: Context) {
        val p = ctx.getSharedPreferences("watched", Context.MODE_PRIVATE)
        sp = p
        ids.clear()
        p.getString("ids", "")!!.split(',').filter { it.length == 11 }.forEach { ids.add(it) }
    }

    @Synchronized
    fun add(videoId: String) {
        ids.remove(videoId)
        ids.add(videoId)
        while (ids.size > MAX) ids.remove(ids.first())
        sp?.edit()?.putString("ids", ids.joinToString(","))?.apply()
    }

    @Synchronized
    fun contains(videoId: String) = videoId in ids
}
