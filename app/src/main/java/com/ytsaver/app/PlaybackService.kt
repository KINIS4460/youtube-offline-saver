package com.ytsaver.app

import android.app.PendingIntent
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.launch
import java.io.File

/**
 * 저장한 영상을 실제로 재생하는 곳. 화면(PlayerActivity)이 꺼져도 소리를 계속 낼 수 있게 서비스로 둔다.
 * 보던 위치를 몇 초마다 시청 기록(History)에 적고, 다음 영상으로 넘어가면 그 영상도 보던 곳부터 튼다.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private lateinit var player: ExoPlayer
    private lateinit var prefs: Prefs
    private var session: MediaSession? = null
    private var prefListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private val handler = Handler(Looper.getMainLooper())
    private var ticks = 0

    private val tick = object : Runnable {
        override fun run() {
            record()
            if (++ticks % 4 == 0) History.flush()
            if (sleepAt in 1..System.currentTimeMillis()) {
                sleepAt = 0
                player.pause()
                return
            }
            handler.postDelayed(this, TICK)
        }
    }

    /** 영상을 지우면 재생 목록에서도 뺀다. 지금 보던 걸 지웠으면 다음 영상으로 넘어가고, 없으면 끝낸다. */
    private val libraryListener: () -> Unit = {
        for (i in player.mediaItemCount - 1 downTo 0) {
            if (Library.byKey(player.getMediaItemAt(i).mediaId) != null) continue
            if (i == player.currentMediaItemIndex && !player.hasNextMediaItem()) player.clearMediaItems()
            else player.removeMediaItem(i)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs.get(this)
        // 휴대폰 칩이 못 푸는 영상(오래된 폰의 4K AV1 등)은 소프트웨어로라도 튼다
        player = ExoPlayer.Builder(this, DefaultRenderersFactory(this).setEnableDecoderFallback(true))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                true,   // 전화가 오거나 다른 앱이 소리를 내면 알아서 멈춤
            )
            .setHandleAudioBecomingNoisy(true)   // 이어폰이 빠지면 멈춤
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setSeekBackIncrementMs(SEEK)
            .setSeekForwardIncrementMs(SEEK)
            .build()
        applyPauseAtEnd()
        player.setPlaybackSpeed(prefs.speed)
        player.addListener(listener)
        prefListener = prefs.listen { if (it == Prefs.AUTO_NEXT) applyPauseAtEnd() }
        Library.listeners.add(libraryListener)

        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).setChannelName(R.string.channel_playback).build()
                .apply { setSmallIcon(R.drawable.ic_play) }
        )
        session = MediaSession.Builder(this, player)
            .setCallback(callback)
            .setSessionActivity(
                PendingIntent.getActivity(
                    this, 0,
                    Intent(this, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            )
            .build()
    }

    private fun applyPauseAtEnd() {
        player.pauseAtEndOfMediaItems = !prefs.autoNext || sleepAtEnd
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /** 최근 앱 목록에서 앱을 밀어서 끄면: 소리가 나오는 중이 아니면 같이 끝낸다 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val audioOk = current()?.isAudio == true || prefs.keepPlaying
        if (!player.playWhenReady || !audioOk || player.mediaItemCount == 0 || player.playbackState == Player.STATE_ENDED) {
            player.pause()
            stopSelf()
        }
    }

    override fun onDestroy() {
        record()
        History.flush()
        handler.removeCallbacks(tick)
        Library.listeners.remove(libraryListener)
        prefListener?.let { prefs.unlisten(it) }
        instance = null
        currentKey = null
        sleepAt = 0
        sleepAtEnd = false
        session?.release()
        session = null
        player.release()
        super.onDestroy()
    }

    private fun current(): SavedVideo? = Library.byKey(player.currentMediaItem?.mediaId)

    /** 지금 위치를 시청 기록에 적는다 */
    private fun record() {
        val v = current() ?: return
        val state = player.playbackState
        if (state != Player.STATE_READY && state != Player.STATE_BUFFERING) return
        val pos = player.currentPosition
        if (pos < 1000) return
        History.update(v, pos, player.duration.takeIf { it != C.TIME_UNSET } ?: 0L)
        if (v.durationMs <= 0 && player.duration > 0) {
            val d = player.duration
            Library.update(v.key) { it.copy(durationMs = d) }
        }
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            handler.removeCallbacks(tick)
            if (isPlaying) {
                handler.postDelayed(tick, TICK)
            } else {
                record()
                History.flush()
            }
        }

        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            val oldKey = old.mediaItem?.mediaId ?: return
            val ended = reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION
            if (!ended && oldKey == new.mediaItem?.mediaId) return
            // 다른 영상으로 넘어갔다: 방금 보던 영상의 마지막 위치를 적는다
            val v = Library.byKey(oldKey) ?: return
            if (ended || old.positionMs > 1000) History.update(v, old.positionMs, v.durationMs, ended)
            History.flush()
        }

        override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
            currentKey = item?.mediaId
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) return
            // [이전]으로 돌아간 영상이 뒤에서 한 번 더 나오지 않게 뺀다
            for (i in player.mediaItemCount - 1 downTo player.currentMediaItemIndex + 1) {
                if (player.getMediaItemAt(i).mediaId == item?.mediaId) player.removeMediaItem(i)
            }
            val at = item?.let { History.resumeAt(it.mediaId) } ?: 0L
            if (at > 0 && player.currentPosition < 1000) player.seekTo(at)
            App.scope.launch { Housekeeping.autoDelete(applicationContext) }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // [다음 영상 자동 재생]이 꺼져 있으면 영상 끝에서 여기로 온다
            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                markEnded()
                sleepAtEnd = false
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_ENDED) markEnded()
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.w("Playback", "${player.currentMediaItem?.mediaId} ${error.errorCodeName}", error)
            // 파일이 없어진 영상이면 건너뛴다 (못 트는 영상이면 화면에서 안내한다)
            val v = current()
            if (v != null && !MediaSaver.exists(this@PlaybackService, v.uri) && player.hasNextMediaItem()) {
                player.removeMediaItem(player.currentMediaItemIndex)
                player.prepare()
            }
        }
    }

    private fun markEnded() {
        val v = current() ?: return
        History.update(v, player.currentPosition, player.duration.takeIf { it != C.TIME_UNSET } ?: 0L, ended = true)
        History.flush()
    }

    private val callback = object : MediaSession.Callback {
        /** 화면에서는 영상 이름표(key)만 보내고, 실제 파일 주소는 여기서 붙인다 */
        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> =
            Futures.immediateFuture(
                mediaItems.mapNotNull { m -> Library.byKey(m.mediaId)?.let { item(it) } }.toMutableList()
            )
    }

    private fun item(v: SavedVideo): MediaItem {
        val art: File = Thumbs.file(this, v.videoId)
        return MediaItem.Builder()
            .setMediaId(v.key)
            .setUri(Uri.parse(v.uri))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(v.title)
                    .setArtist(v.channel.ifBlank { null })
                    .setArtworkUri(if (art.exists()) Uri.fromFile(art) else null)
                    .build()
            )
            .build()
    }

    companion object {
        private const val TICK = 3000L
        const val SEEK = 10_000L

        /** 지금 플레이어에 올라와 있는 영상 (자동 삭제에서 빼려고) */
        @Volatile var currentKey: String? = null
            private set

        private var instance: PlaybackService? = null

        /** 취침 타이머: 이 시각이 되면 멈춘다 (0 = 꺼짐) */
        var sleepAt = 0L

        /** 취침 타이머: 지금 영상이 끝나면 멈춘다 */
        var sleepAtEnd = false
            set(v) {
                field = v
                instance?.applyPauseAtEnd()
            }

        /** 작은 창을 닫았을 때처럼 화면 없이 재생을 끝낼 때 */
        fun close() {
            instance?.player?.run {
                pause()
                clearMediaItems()
            }
        }
    }
}
