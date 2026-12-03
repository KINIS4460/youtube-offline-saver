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
    val quality: String,
) {
    fun toJson() = JSONObject().apply {
        put("videoId", videoId); put("title", title); put("uri", uri)
        put("isAudio", isAudio); put("sizeBytes", sizeBytes); put("savedAt", savedAt)
        put("quality", quality)
    }

    companion object {
        fun fromJson(o: JSONObject) = SavedVideo(
            o.getString("videoId"), o.optString("title"), o.getString("uri"),
            o.optBoolean("isAudio"), o.optLong("sizeBytes"), o.optLong("savedAt"),
            o.optString("quality", "720"),
        )
    }
}

/** 저장 완료된 영상 목록 (앱 내부 library.json) */
object Library {
    private val items = mutableListOf<SavedVideo>()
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
                for (i in 0 until arr.length()) items.add(SavedVideo.fromJson(arr.getJSONObject(i)))
            } catch (_: Exception) {
            }
        }
    }

    @Synchronized
    fun all(): List<SavedVideo> = items.sortedByDescending { it.savedAt }

    @Synchronized
    fun contains(videoId: String, audio: Boolean) =
        items.any { it.videoId == videoId && it.isAudio == audio }

    @Synchronized
    fun containsAny(videoId: String) = items.any { it.videoId == videoId }

    @Synchronized
    fun add(v: SavedVideo) {
        items.removeAll { it.videoId == v.videoId && it.isAudio == v.isAudio }
        items.add(v)
        save()
    }

    @Synchronized
    fun remove(v: SavedVideo) {
        items.remove(v)
        save()
    }

    private fun save() {
        val arr = JSONArray()
        items.forEach { arr.put(it.toJson()) }
        file?.let { f ->
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(arr.toString())
            tmp.renameTo(f)
        }
        main.post { listeners.forEach { it() } }
    }
}
