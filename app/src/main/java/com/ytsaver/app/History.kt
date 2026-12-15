package com.ytsaver.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

/** 영상 하나를 어디까지, 언제 봤는지 */
data class WatchRecord(
    val videoId: String,
    val isAudio: Boolean,
    val title: String,
    val channel: String,
    val durationMs: Long,
    /** 이어 볼 위치. 처음이거나 끝까지 봤으면 0 */
    val positionMs: Long,
    /** 끝까지 본 적이 있는지 */
    val done: Boolean,
    val doneAt: Long,
    val lastAt: Long,
) {
    val key: String get() = SavedVideo.keyOf(videoId, isAudio)

    /** 보던 중이라 이어 볼 게 남아 있는지 */
    val partial: Boolean get() = positionMs > 0

    /** 썸네일 아래 빨간 줄 길이 (0~1) */
    val fraction: Float
        get() = when {
            positionMs > 0 && durationMs > 0 -> (positionMs.toFloat() / durationMs).coerceIn(0.02f, 1f)
            done -> 1f
            else -> 0f
        }

    fun toJson() = JSONObject().apply {
        put("videoId", videoId); put("isAudio", isAudio); put("title", title); put("channel", channel)
        put("durationMs", durationMs); put("positionMs", positionMs)
        put("done", done); put("doneAt", doneAt); put("lastAt", lastAt)
    }

    companion object {
        fun fromJson(o: JSONObject) = WatchRecord(
            o.getString("videoId"), o.optBoolean("isAudio"), o.optString("title"), o.optString("channel"),
            o.optLong("durationMs"), o.optLong("positionMs"),
            o.optBoolean("done"), o.optLong("doneAt"), o.optLong("lastAt"),
        )
    }
}

/**
 * 앱 안에서 본 영상 기록 (앱 내부 history.json). 휴대폰 밖으로 나가지 않는다.
 * 영상을 지워도 기록은 남아서, 다시 받으면 보던 곳부터 이어진다.
 */
object History {
    /** 이만큼은 봐야 "보던 영상"으로 친다 */
    private const val RESUME_MIN = 5_000L
    private const val MAX = 2000

    /** [소리만] 저장한 것 중 이보다 긴 것(강의, 팟캐스트)만 듣던 곳을 기억한다 */
    private const val LONG_AUDIO = 20 * 60_000L

    private val map = HashMap<String, WatchRecord>()
    private var file: File? = null
    private var dirty = false
    private var saving = false
    val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    /** 끝에서 이만큼 안쪽이면 다 본 걸로 친다: 길이의 5%, 최대 1분 (엔딩 화면까지 안 봐도 되게) */
    private fun endMargin(durMs: Long) = (durMs / 20).coerceAtMost(60_000L)

    @Synchronized
    fun load(ctx: Context) {
        val f = File(ctx.filesDir, "history.json")
        file = f
        map.clear()
        if (!f.exists()) return
        try {
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) WatchRecord.fromJson(arr.getJSONObject(i)).let { map[it.key] = it }
        } catch (e: Exception) {
            Log.w("History", "load", e)
        }
    }

    @Synchronized
    fun get(key: String): WatchRecord? = map[key]

    /** 최근에 본 순서 */
    @Synchronized
    fun all(): List<WatchRecord> = map.values.sortedByDescending { it.lastAt }

    @Synchronized
    fun snapshot(): Map<String, WatchRecord> = HashMap(map)

    /** 이어 볼 위치 (없으면 0) */
    fun resumeAt(key: String): Long = get(key)?.positionMs ?: 0L

    /** 재생하면서 계속 부른다. ended = 끝까지 재생됨 */
    fun update(v: SavedVideo, posMs: Long, durMs: Long, ended: Boolean = false) {
        val dur = if (durMs > 0) durMs else v.durationMs
        val finished = ended || (dur > 0 && dur - posMs <= endMargin(dur))
        val now = System.currentTimeMillis()
        synchronized(this) {
            val old = map[v.key]
            map[v.key] = WatchRecord(
                v.videoId, v.isAudio, v.title, v.channel, dur,
                // 노래처럼 짧은 소리는 다음에 들을 때 처음부터 나오는 게 자연스럽다
                positionMs = if (finished || posMs < RESUME_MIN || v.isAudio && dur < LONG_AUDIO) 0 else posMs,
                done = finished || old?.done == true,
                doneAt = if (finished) now else old?.doneAt ?: 0L,
                lastAt = now,
            )
            dirty = true
        }
        // 여기서 본 영상도 [이미 본 영상은 건너뛰기]에 들어가게
        if (finished || posMs >= 30_000) Watched.add(v.videoId)
        changed()
    }

    fun setDone(list: Collection<SavedVideo>, done: Boolean) {
        val now = System.currentTimeMillis()
        synchronized(this) {
            for (v in list) {
                val old = map[v.key]
                if (done) {
                    map[v.key] = WatchRecord(
                        v.videoId, v.isAudio, v.title, v.channel, old?.durationMs ?: v.durationMs,
                        0, true, now, old?.lastAt ?: now,
                    )
                } else {
                    map.remove(v.key)
                }
            }
            dirty = true
        }
        if (done) list.forEach { Watched.add(it.videoId) }
        changed()
        flush()
    }

    /** 처음부터 보기: 이어 볼 위치만 지운다 */
    fun rewind(key: String) {
        synchronized(this) {
            val old = map[key] ?: return
            if (old.positionMs == 0L) return
            map[key] = old.copy(positionMs = 0)
            dirty = true
        }
        changed()
    }

    fun remove(key: String) {
        synchronized(this) {
            if (map.remove(key) == null) return
            dirty = true
        }
        changed()
        flush()
    }

    fun clear() {
        synchronized(this) {
            map.clear()
            dirty = true
        }
        changed()
        flush()
    }

    private fun changed() {
        main.post { listeners.forEach { it() } }
    }

    /** 바뀐 게 있으면 파일에 쓴다 (백그라운드). 재생 중에는 몇 초마다, 멈추면 바로 부른다. */
    fun flush() {
        synchronized(this) {
            if (!dirty || saving) return
            saving = true
        }
        App.scope.launch {
            while (true) {
                val text: String
                synchronized(this@History) {
                    if (!dirty) { saving = false; return@launch }
                    dirty = false
                    if (map.size > MAX) {
                        val keep = map.values.sortedByDescending { it.lastAt }.take(MAX).map { it.key }.toSet()
                        map.keys.retainAll { it in keep || Library.byKey(it) != null }
                    }
                    val arr = JSONArray()
                    map.values.forEach { arr.put(it.toJson()) }
                    text = arr.toString()
                }
                try {
                    file?.let { f ->
                        val tmp = File(f.parentFile, f.name + ".tmp")
                        tmp.writeText(text)
                        tmp.renameTo(f)
                    }
                } catch (e: Exception) {
                    Log.w("History", "save", e)
                }
            }
        }
    }
}
