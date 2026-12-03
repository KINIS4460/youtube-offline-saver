package com.ytsaver.app

import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

/** 저장한 영상 재생 (인터넷 없어도 됨). 다음/이전 버튼으로 저장한 영상을 차례로 본다. */
class PlayerActivity : AppCompatActivity() {
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var titleView: TextView
    private var startPos = 0L
    private var startIndex = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        playerView = findViewById(R.id.playerView)
        titleView = findViewById(R.id.playerTitle)
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { vis ->
            titleView.isVisible = vis == android.view.View.VISIBLE
        })
        savedInstanceState?.let {
            startIndex = it.getInt("index")
            startPos = it.getLong("pos")
        }
    }

    override fun onStart() {
        super.onStart()
        val items = Library.all()
        if (items.isEmpty()) { finish(); return }
        val wanted = intent.getStringExtra(EXTRA_URI)
        val idx = if (startPos > 0 || startIndex > 0) startIndex
        else items.indexOfFirst { it.uri == wanted }.coerceAtLeast(0)

        val p = ExoPlayer.Builder(this).build()
        player = p
        playerView.player = p
        p.setMediaItems(
            items.map {
                MediaItem.Builder()
                    .setUri(Uri.parse(it.uri))
                    .setMediaMetadata(MediaMetadata.Builder().setTitle(it.title).build())
                    .build()
            },
            idx, startPos,
        )
        p.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                titleView.text = mediaItem?.mediaMetadata?.title ?: ""
            }
        })
        titleView.text = items[idx].title
        p.prepare()
        p.play()
    }

    override fun onStop() {
        player?.let {
            startIndex = it.currentMediaItemIndex
            startPos = it.currentPosition
            it.release()
        }
        player = null
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("index", startIndex)
        outState.putLong("pos", startPos)
    }

    companion object {
        const val EXTRA_URI = "uri"
    }
}
