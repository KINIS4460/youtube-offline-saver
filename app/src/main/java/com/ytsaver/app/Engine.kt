package com.ytsaver.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 다운로드 엔진(yt-dlp + 파이썬 + ffmpeg) 준비와 자동 업데이트.
 * 유튜브가 바뀌면 yt-dlp 새 버전이 금방 나오므로, 앱을 다시 설치하지 않아도
 * 12시간마다 최신 yt-dlp를 내려받는다.
 */
object Engine {
    enum class State { NOT_READY, PREPARING, UPDATING, READY, FAILED }

    @Volatile var state = State.NOT_READY
        private set
    @Volatile var message = "다운로드 엔진 준비 전"
        private set

    private val mutex = Mutex()
    @Volatile private var initialized = false
    val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    private const val UPDATE_INTERVAL = 12L * 60 * 60 * 1000

    private fun set(s: State, msg: String) {
        state = s
        message = msg
        main.post { listeners.forEach { it() } }
    }

    fun warmUp(ctx: Context) {
        App.scope.launch {
            try {
                ensureReady(ctx)
            } catch (e: Exception) {
                Log.e("Engine", "warmUp failed", e)
            }
        }
    }

    private fun initIfNeeded(ctx: Context) {
        if (initialized) return
        set(State.PREPARING, "다운로드 엔진 준비 중… (처음 한 번은 조금 걸려요)")
        try {
            YoutubeDL.getInstance().init(ctx.applicationContext)
            FFmpeg.getInstance().init(ctx.applicationContext)
            initialized = true
        } catch (e: Exception) {
            set(State.FAILED, "엔진 준비 실패: ${e.message}")
            throw e
        }
    }

    /** 다운로드 전에 호출. 엔진을 준비하고, 오래됐으면 업데이트까지 끝낸 뒤 돌아온다. */
    suspend fun ensureReady(ctx: Context) = mutex.withLock {
        initIfNeeded(ctx)
        val prefs = Prefs.get(ctx)
        if (System.currentTimeMillis() - prefs.lastEngineUpdate > UPDATE_INTERVAL) {
            doUpdate(ctx)
        }
        if (state != State.READY) set(State.READY, "엔진 준비됨 · yt-dlp ${version(ctx)}")
    }

    /** "엔진 업데이트" 버튼 */
    suspend fun forceUpdate(ctx: Context): String = mutex.withLock {
        initIfNeeded(ctx)
        val r = doUpdate(ctx)
        set(State.READY, "엔진 준비됨 · yt-dlp ${version(ctx)}")
        r
    }

    private fun doUpdate(ctx: Context): String {
        set(State.UPDATING, "다운로드 엔진 최신 버전 확인 중…")
        return try {
            val st = YoutubeDL.getInstance()
                .updateYoutubeDL(ctx.applicationContext, YoutubeDL.UpdateChannel.STABLE)
            Prefs.get(ctx).lastEngineUpdate = System.currentTimeMillis()
            if (st == YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE) "이미 최신 버전이에요 (${version(ctx)})"
            else "최신 버전으로 업데이트했어요 (${version(ctx)})"
        } catch (e: Exception) {
            Log.e("Engine", "update failed", e)
            "업데이트 실패 (인터넷 확인): ${e.message?.take(80)}"
        }
    }

    fun version(ctx: Context): String = try {
        (YoutubeDL.getInstance().version(ctx) ?: YoutubeDL.getInstance().versionName(ctx) ?: "?")
            .removePrefix("yt-dlp").trim()
    } catch (e: Exception) {
        "?"
    }
}
