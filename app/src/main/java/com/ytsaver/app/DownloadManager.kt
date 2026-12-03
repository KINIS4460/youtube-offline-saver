package com.ytsaver.app

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.yausername.youtubedl_android.YoutubeDL
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

data class Task(
    val id: Long,
    val videoId: String,
    val title: String,
    val quality: String,
    val skipLong: Boolean,
) {
    val isAudio get() = quality == "audio"

    fun toJson() = JSONObject().apply {
        put("id", id); put("videoId", videoId); put("title", title)
        put("quality", quality); put("skipLong", skipLong)
    }

    companion object {
        fun fromJson(o: JSONObject) = Task(
            o.getLong("id"), o.getString("videoId"), o.optString("title"),
            o.optString("quality", "720"), o.optBoolean("skipLong"),
        )
    }
}

data class FeedItem(val videoId: String, val title: String)

/** 지금 받고 있는 영상 하나의 진행 상황 */
class Running(val task: Task) {
    @Volatile var percent = 0f      // 0~100
    @Volatile var stage = "준비 중…"
}

/**
 * 다운로드 대기열. 실제 다운로드는 DownloadService가 여러 개를 동시에 꺼내서 처리한다.
 * 앱이 꺼지거나 휴대폰을 껐다 켜도 대기열은 저장돼 있다가 이어서 받는다.
 */
object DownloadManager {
    private val lock = Any()
    private val queue = ArrayList<Task>()
    private val running = LinkedHashMap<Long, Running>()
    @Volatile var doneCount = 0
    @Volatile var skipCount = 0
    val failed = ArrayList<Pair<Task, String>>()
    @Volatile var lastMessage = ""
    @Volatile var cancelGeneration = 0

    private var prefs: android.content.SharedPreferences? = null
    private var nextId = SystemClock.elapsedRealtime()
    val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var lastNotify = 0L

    fun load(ctx: Context) {
        val sp = ctx.getSharedPreferences("queue", Context.MODE_PRIVATE)
        prefs = sp
        synchronized(lock) {
            queue.clear()
            try {
                val arr = JSONArray(sp.getString("pending", "[]"))
                for (i in 0 until arr.length()) queue.add(Task.fromJson(arr.getJSONObject(i)))
            } catch (_: Exception) {
            }
            nextId = maxOf(System.currentTimeMillis(), (queue.maxOfOrNull { it.id } ?: 0) + 1)
        }
    }

    private fun persist() {
        val arr = JSONArray()
        synchronized(lock) {
            running.values.forEach { arr.put(it.task.toJson()) }   // 받는 중이던 것도 다음에 다시 받도록
            queue.forEach { arr.put(it.toJson()) }
        }
        prefs?.edit()?.putString("pending", arr.toString())?.apply()
    }

    fun notifyChanged(throttle: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (throttle && now - lastNotify < 250) return
        lastNotify = now
        main.post { listeners.forEach { it() } }
    }

    fun pendingCount(): Int = synchronized(lock) { queue.size }
    fun runningList(): List<Running> = synchronized(lock) { running.values.toList() }
    fun isActive(): Boolean = synchronized(lock) { running.isNotEmpty() || queue.isNotEmpty() }
    fun finishedCount(): Int = doneCount + skipCount + synchronized(lock) { failed.size }
    fun totalInSession(): Int = synchronized(lock) { doneCount + skipCount + failed.size + queue.size + running.size }

    fun isQueued(videoId: String): Boolean = synchronized(lock) {
        running.values.any { it.task.videoId == videoId } || queue.any { it.videoId == videoId }
    }

    fun progressOf(videoId: String): Running? = synchronized(lock) { running.values.firstOrNull { it.task.videoId == videoId } }

    /** 이번 묶음 전체 진행률 0~100 (끝난 영상 + 받는 중인 영상의 진행률) */
    fun overallPercent(): Float = synchronized(lock) {
        val total = doneCount + skipCount + failed.size + queue.size + running.size
        if (total == 0) 0f
        else ((doneCount + skipCount + failed.size) * 100f + running.values.sumOf { it.percent.toDouble() }.toFloat()) / total
    }

    fun setProgress(taskId: Long, pct: Float, stage: String) {
        synchronized(lock) { running[taskId] }?.let { it.percent = pct; it.stage = stage }
        notifyChanged(throttle = true)
    }

    /** 이미 저장했거나 대기 중인 영상은 빼고 넣는다. 실제로 추가된 개수를 돌려준다. */
    fun enqueue(ctx: Context, items: List<FeedItem>, quality: String, skipLong: Boolean): Int {
        val audio = quality == "audio"
        var added = 0
        synchronized(lock) {
            if (running.isEmpty() && queue.isEmpty()) {
                doneCount = 0; skipCount = 0; failed.clear()
            }
            for (it in items) {
                if (Library.contains(it.videoId, audio)) continue
                if (running.values.any { r -> r.task.videoId == it.videoId } || queue.any { q -> q.videoId == it.videoId }) continue
                queue.add(Task(nextId++, it.videoId, it.title, quality, skipLong))
                added++
            }
        }
        if (added > 0) {
            persist()
            startService(ctx)
            Watchdog.schedule(ctx)
        }
        notifyChanged()
        return added
    }

    fun startService(ctx: Context) {
        if (!isActive()) return
        ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java))
    }

    /** 서비스가 호출: 다음 할 일 꺼내기 (멈춤 상태면 null) */
    fun next(): Task? {
        val t = synchronized(lock) {
            if (paused) return null
            var n: Task? = null
            while (queue.isNotEmpty() && n == null) {
                val c = queue.removeAt(0)
                if (!Library.contains(c.videoId, c.isAudio)) n = c
            }
            if (n != null) running[n.id] = Running(n)
            n
        }
        if (t != null) {
            persist()
            notifyChanged()
        }
        return t
    }

    fun finish(task: Task, result: Downloader.Result) {
        when (result) {
            is Downloader.Result.Ok -> {
                Library.add(result.saved); doneCount++
                lastMessage = "저장 완료: ${result.saved.title}"
            }
            is Downloader.Result.Skipped -> {
                skipCount++; lastMessage = "건너뜀: ${task.title} (${result.reason})"
            }
            is Downloader.Result.Failed -> {
                synchronized(lock) { failed.add(task to result.error) }
                lastMessage = "실패: ${task.title}"
            }
            Downloader.Result.Canceled -> {}
        }
        synchronized(lock) { running.remove(task.id) }
        persist()
        notifyChanged()
    }

    fun cancelAll() {
        cancelGeneration++
        val cur: List<Task>
        synchronized(lock) {
            queue.clear()
            cur = running.values.map { it.task }
        }
        cur.forEach {
            try {
                YoutubeDL.getInstance().destroyProcessById(it.id.toString())
            } catch (_: Exception) {
            }
        }
        lastMessage = "모두 취소했어요"
        persist()
        notifyChanged()
    }

    /** 안드로이드가 서비스를 멈추게 할 때: 받던 영상을 대기열 맨 앞으로 되돌리고 멈춘다 */
    @Volatile var paused = false
        private set

    fun pauseAll() {
        paused = true
        cancelGeneration++
        val cur: List<Task>
        synchronized(lock) {
            cur = running.values.map { it.task }
            queue.addAll(0, cur)
            running.clear()
        }
        persist()
        cur.forEach {
            try {
                YoutubeDL.getInstance().destroyProcessById(it.id.toString())
            } catch (_: Exception) {
            }
        }
        notifyChanged()
    }

    fun resume() {
        paused = false
    }

    fun retryFailed(ctx: Context): Int {
        val list = synchronized(lock) { failed.toList().also { failed.clear() } }
        if (list.isEmpty()) return 0
        synchronized(lock) {
            list.forEach { (t, _) -> queue.add(t.copy(id = nextId++)) }
        }
        persist()
        startService(ctx)
        Watchdog.schedule(ctx)
        notifyChanged()
        return list.size
    }
}
