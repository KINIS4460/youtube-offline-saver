package com.ytsaver.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

data class SavedVideo(
    val videoId: String,
    val title: String,
    val uri: String,
    val isAudio: Boolean,
    val sizeBytes: Long,
    val savedAt: Long,
    /** 실제로 받은 화질: "2160", "1440", "1080" … 또는 "audio" */
    val quality: String,
    val channel: String = "",
    val durationMs: Long = 0,
    val favorite: Boolean = false,
) {
    /** 같은 영상도 [영상]과 [소리만]을 따로 저장할 수 있어서 둘을 구분하는 이름표 */
    val key: String get() = keyOf(videoId, isAudio)

    fun toJson() = JSONObject().apply {
        put("videoId", videoId); put("title", title); put("uri", uri)
        put("isAudio", isAudio); put("sizeBytes", sizeBytes); put("savedAt", savedAt)
        put("quality", quality); put("channel", channel); put("durationMs", durationMs)
        put("favorite", favorite)
    }

    companion object {
        fun keyOf(videoId: String, audio: Boolean) = if (audio) "$videoId:a" else videoId

        fun fromJson(o: JSONObject) = SavedVideo(
            o.getString("videoId"), o.optString("title"), o.getString("uri"),
            o.optBoolean("isAudio"), o.optLong("sizeBytes"), o.optLong("savedAt"),
            o.optString("quality", "720"), o.optString("channel"), o.optLong("durationMs"),
            o.optBoolean("favorite"),
        )
    }
}

/** 저장 완료된 영상 목록 (앱 내부 library.json) */
object Library {
    private val items = LinkedHashMap<String, SavedVideo>()
    private var file: File? = null
    val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    @Synchronized
    fun load(ctx: Context) {
        val f = File(ctx.filesDir, "library.json")
        file = f
        items.clear()
        if (f.exists()) {
            try {
                val arr = JSONArray(f.readText())
                for (i in 0 until arr.length()) SavedVideo.fromJson(arr.getJSONObject(i)).let { items[it.key] = it }
            } catch (_: Exception) {
            }
        }
    }

    @Synchronized
    fun all(): List<SavedVideo> = items.values.sortedByDescending { it.savedAt }

    @Synchronized
    fun byKey(key: String?): SavedVideo? = items[key]

    @Synchronized
    fun contains(videoId: String, audio: Boolean) = items.containsKey(SavedVideo.keyOf(videoId, audio))

    @Synchronized
    fun containsAny(videoId: String) = find(videoId) != null

    /** 영상으로 저장한 게 있으면 그걸, 없으면 소리만 저장한 걸 돌려준다 */
    @Synchronized
    fun find(videoId: String): SavedVideo? = items[videoId] ?: items[SavedVideo.keyOf(videoId, true)]

    /** 목록에 넣는다. 같은 영상이 이미 있었으면(다른 화질로 다시 받은 경우) 예전 것을 돌려준다. */
    @Synchronized
    fun add(v: SavedVideo): SavedVideo? {
        val old = items.remove(v.key)
        items[v.key] = if (old?.favorite == true) v.copy(favorite = true) else v
        save()
        return old
    }

    @Synchronized
    fun addAll(list: List<SavedVideo>) {
        if (list.isEmpty()) return
        list.forEach { items[it.key] = it }
        save()
    }

    /** 이미 있는 항목의 내용만 바꾼다 (그사이 지워졌으면 아무것도 안 함) */
    @Synchronized
    fun update(key: String, change: (SavedVideo) -> SavedVideo) {
        val old = items[key] ?: return
        val new = change(old)
        if (new == old) return
        items[key] = new
        save()
    }

    @Synchronized
    fun remove(keys: Collection<String>) {
        var changed = false
        keys.forEach { if (items.remove(it) != null) changed = true }
        if (changed) save()
    }

    private fun save() {
        val arr = JSONArray()
        items.values.forEach { arr.put(it.toJson()) }
        file?.let { f ->
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(arr.toString())
            tmp.renameTo(f)
        }
        main.post { listeners.forEach { it() } }
    }
}
