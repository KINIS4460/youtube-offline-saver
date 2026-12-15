package com.ytsaver.app

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Rational
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import com.google.common.util.concurrent.ListenableFuture

/**
 * 저장한 영상 보기. 실제 재생은 PlaybackService가 하고, 여기는 화면과 조작만 맡는다.
 *  - 세로: 위에 영상, 아래에 정보와 다음 영상 / 가로: 영상만 꽉 차게
 *  - 두 번 톡톡 = 10초 이동, 길게 누르는 동안 = 2배속, 두 손가락으로 벌리기 = 화면 채우기
 */
@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {
    private lateinit var prefs: Prefs
    private lateinit var root: LinearLayout
    private lateinit var statusStrip: View
    private lateinit var box: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var cover: ImageView
    private lateinit var topBar: View
    private lateinit var topTitle: TextView
    private lateinit var btnPip: View
    private lateinit var seekLeft: TextView
    private lateinit var seekRight: TextView
    private lateinit var topHint: TextView
    private lateinit var endCard: View
    private lateinit var endNext: View
    private lateinit var list: RecyclerView

    private lateinit var title: TextView
    private lateinit var meta: TextView
    private lateinit var chipFavorite: Chip
    private lateinit var chipSpeed: Chip
    private lateinit var chipSleep: Chip
    private lateinit var nextTitle: TextView
    private lateinit var autoNext: MaterialSwitch
    private val nextVideos = VideoAdapter(onClick = { playFromQueue(it) }, onMore = { a, v -> showMenu(a, v, inQueue = true) })

    private var future: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null

    /** 새로 열린 거라 인텐트에 적힌 영상을 틀어야 하는지 */
    private var pendingStart = false
    private var forcedFull = false
    private var inPip = false
    private var bars = Insets.NONE
    private var shownFull: Boolean? = null
    private var controlsVisible = false

    private val handler = Handler(Looper.getMainLooper())
    private val libraryListener: () -> Unit = { refresh() }
    private val everySecond = object : Runnable {
        override fun run() {
            refreshSleep()
            refreshEnd()
            handler.postDelayed(this, 1000)
        }
    }

    private val tablet get() = resources.configuration.smallestScreenWidthDp >= 600
    private val landscape get() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    private val isFull get() = inPip || forcedFull || landscape && !tablet && !isInMultiWindowMode

    private fun current(): SavedVideo? = Library.byKey(controller?.currentMediaItem?.mediaId)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        setContentView(R.layout.activity_player)
        prefs = Prefs.get(this)
        pendingStart = savedInstanceState == null

        root = findViewById(R.id.root)
        statusStrip = findViewById(R.id.statusStrip)
        box = findViewById(R.id.playerBox)
        playerView = findViewById(R.id.playerView)
        topBar = findViewById(R.id.topBar)
        topTitle = findViewById(R.id.topTitle)
        btnPip = findViewById(R.id.btnPip)
        seekLeft = findViewById(R.id.seekLeft)
        seekRight = findViewById(R.id.seekRight)
        topHint = findViewById(R.id.topHint)
        endCard = findViewById(R.id.endCard)
        endNext = findViewById(R.id.endNext)
        list = findViewById(R.id.list)

        setupList()
        setupPlayerView()

        findViewById<View>(R.id.btnBack).setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        btnPip.setOnClickListener { enterPip() }
        findViewById<View>(R.id.endReplay).setOnClickListener { replay() }
        findViewById<MaterialButton>(R.id.endDelete).setOnClickListener {
            current()?.let { v -> VideoActions.confirmDelete(this, listOf(v)) }
        }
        endNext.setOnClickListener { controller?.run { seekToNextMediaItem(); play() } }

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            applyLayout()
            insets
        }
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) root.post { applyLayout() }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isFull && !inPip) toggleFullscreen() else finish()
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // 알림을 눌러서 돌아온 거면 보던 영상 그대로 둔다
        if (!intent.hasExtra(EXTRA_KEY)) return
        setIntent(intent)
        pendingStart = true
        startFromIntent()
    }

    override fun onStart() {
        super.onStart()
        Library.listeners.add(libraryListener)
        handler.post(everySecond)
        tilt.enable()
        val f = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        future = f
        f.addListener({
            if (future !== f || f.isCancelled) return@addListener
            val c = try { f.get() } catch (e: Exception) { finish(); return@addListener }
            controller = c
            c.addListener(listener)
            playerView.player = c
            startFromIntent()
            refresh()
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onStop() {
        super.onStop()
        Library.listeners.remove(libraryListener)
        handler.removeCallbacks(everySecond)
        tilt.disable()
        controller?.let { c ->
            // 화면을 벗어나면 영상은 멈춘다. 소리만 저장한 건 계속 나오고, 영상도 설정을 켜 두면 소리가 계속 나온다.
            val keep = isChangingConfigurations || current()?.isAudio == true || prefs.keepPlaying
            if (!keep) c.pause()
            c.removeListener(listener)
        }
        playerView.player = null
        controller = null
        future?.let { MediaController.releaseFuture(it) }
        future = null
    }

    /** 뒤로 가면 영상은 끝내고(보던 위치는 저장됨), 소리만 저장한 건 계속 들려준다 */
    override fun finish() {
        controller?.let { c ->
            if (current()?.isAudio != true) {
                c.removeListener(listener)
                c.pause()
                c.clearMediaItems()
            }
        }
        super.finish()
    }

    // ---------------- 재생 시작 ----------------

    private fun startFromIntent() {
        val c = controller ?: return
        val fresh = pendingStart
        pendingStart = false
        val key = intent.getStringExtra(EXTRA_KEY)
        if (c.mediaItemCount > 0 && (!fresh || key == null)) return
        if (key == null || Library.byKey(key) == null) {
            if (c.mediaItemCount == 0) finish()
            return
        }
        if (c.currentMediaItem?.mediaId == key && c.playbackState != Player.STATE_IDLE) {
            if (atEnd(c)) replay() else c.play()
            return
        }
        val queue = intent.getStringArrayListExtra(EXTRA_QUEUE).orEmpty().filter { Library.byKey(it) != null }
            .ifEmpty { listOf(key) }
        val index = queue.indexOf(key).coerceAtLeast(0)
        val at = History.resumeAt(key)
        c.setMediaItems(queue.map { MediaItem.Builder().setMediaId(it).build() }, index, at)
        c.prepare()
        c.play()
        if (at > 0) resumed(at)
    }

    private fun playFromQueue(v: SavedVideo) {
        val c = controller ?: return
        val i = (c.currentMediaItemIndex + 1 until c.mediaItemCount)
            .firstOrNull { c.getMediaItemAt(it).mediaId == v.key } ?: return
        c.seekToDefaultPosition(i)
        c.play()
        list.scrollToPosition(0)
    }

    private fun resumed(at: Long) {
        Snackbar.make(root, "${Fmt.clock(at)}부터 이어서 봐요", Snackbar.LENGTH_LONG)
            .setAction("처음부터") { replay() }
            .show()
    }

    private fun replay() {
        val c = controller ?: return
        c.seekTo(0)
        c.play()
    }

    private fun atEnd(c: Player): Boolean =
        c.playbackState == Player.STATE_ENDED ||
            !c.playWhenReady && c.playbackState == Player.STATE_READY && c.duration > 0 && c.currentPosition >= c.duration - 300

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                if (player.mediaItemCount == 0 && !pendingStart) {
                    if (!isFinishing) finish()   // 마지막 영상까지 지웠다
                    return
                }
                refresh()
            }
            refreshState()
        }

        override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && reason != Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) return
            val at = item?.let { History.resumeAt(it.mediaId) } ?: 0L
            if (at > 0) resumed(at)
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            applyLayout()
            updatePipParams()
        }

        override fun onPlaybackParametersChanged(p: PlaybackParameters) {
            if (speeding) return
            if (prefs.speed != p.speed) prefs.speed = p.speed
            chipSpeed.text = Fmt.speed(p.speed)
        }

        override fun onPlayerError(error: PlaybackException) = showError(error)
    }

    private fun showError(error: PlaybackException) {
        val v = current() ?: return
        if (!MediaSaver.exists(this, v.uri)) return   // 파일이 지워진 영상: 서비스가 다음으로 넘긴다
        MaterialAlertDialogBuilder(this)
            .setTitle("재생할 수 없어요")
            .say(
                "이 휴대폰에서 바로 틀 수 없는 영상이에요. 다른 앱에서는 열릴 수도 있어요.\n" +
                    "화질을 낮춰서 다시 받으면 대부분 나와요.\n\n(${error.errorCodeName})"
            )
            .setPositiveButton("다른 앱으로 열기") { _, _ -> VideoActions.openExternal(this, v) }
            .setNegativeButton("닫기", null)
            .show()
    }

    // ---------------- 아래쪽: 정보, 다음 영상 ----------------

    private fun setupList() {
        list.layoutManager = LinearLayoutManager(this)   // 머리글을 만들기 전에 있어야 한다
        val h = layoutInflater.inflate(R.layout.header_player, list, false)
        title = h.findViewById(R.id.title)
        meta = h.findViewById(R.id.meta)
        chipFavorite = h.findViewById(R.id.chipFavorite)
        chipSpeed = h.findViewById(R.id.chipSpeed)
        chipSleep = h.findViewById(R.id.chipSleep)
        nextTitle = h.findViewById(R.id.nextTitle)
        autoNext = h.findViewById(R.id.autoNext)
        list.adapter = ConcatAdapter(SingleViewAdapter(h), nextVideos)
        list.itemAnimator = null

        chipFavorite.setOnClickListener { current()?.let { VideoActions.toggleFavorite(it) } }
        chipSpeed.setOnClickListener { chooseSpeed() }
        chipSleep.setOnClickListener { chooseSleep() }
        h.findViewById<Chip>(R.id.chipDelete).setOnClickListener {
            current()?.let { v -> VideoActions.confirmDelete(this, listOf(v)) }
        }
        h.findViewById<Chip>(R.id.chipMore).setOnClickListener { a -> current()?.let { showMenu(a, it, inQueue = false) } }
        h.findViewById<View>(R.id.tipBox).apply {
            isVisible = !prefs.playerTipClosed
            findViewById<TextView>(R.id.tipText).text =
                "이렇게 보면 편해요\n" +
                    "• 화면 양쪽을 두 번 톡톡: 10초 앞뒤로\n" +
                    "• 화면을 꾹 누르기: 빠르게 보기\n" +
                    "• 휴대폰을 옆으로 돌리기: 전체 화면\n" +
                    "• 홈으로 나가기: 작은 창으로 계속 보기"
            findViewById<View>(R.id.tipOk).setOnClickListener { prefs.playerTipClosed = true; isVisible = false }
        }
        autoNext.isChecked = prefs.autoNext
        autoNext.setOnCheckedChangeListener { _, b -> prefs.autoNext = b }
    }

    private fun refresh() {
        val c = controller ?: return
        val v = current() ?: return
        title.text = v.title
        topTitle.text = v.title
        meta.text = listOf(
            v.channel, Prefs.qualityLabel(v.quality), Fmt.size(this, v.sizeBytes), "${Fmt.day(v.savedAt)} 저장",
        ).filter { it.isNotBlank() }.joinToString(" · ")
        chipFavorite.setChipIconResource(if (v.favorite) R.drawable.ic_star else R.drawable.ic_star_border)
        chipFavorite.text = if (v.favorite) "즐겨찾기됨" else "즐겨찾기"
        chipSpeed.text = Fmt.speed(prefs.speed)
        cover.isVisible = v.isAudio
        if (v.isAudio) Covers.load(cover, v)

        val hist = History.snapshot()
        val next = (c.currentMediaItemIndex + 1 until c.mediaItemCount)
            .mapNotNull { Library.byKey(c.getMediaItemAt(it).mediaId) }
            .filter { it.key != v.key }.distinctBy { it.key }
        nextTitle.text = when {
            next.isEmpty() -> if (v.isAudio) "이어서 들을 것이 없어요" else "다음 영상이 없어요"
            v.isAudio -> "이어서 듣기 ${next.size}개"
            else -> "다음 영상 ${next.size}개"
        }
        nextVideos.submitList(next.map { n ->
            val r = hist[n.key]
            Row.Item(
                n,
                listOf(
                    Prefs.qualityLabel(n.quality),
                    when { r?.partial == true -> "${Fmt.clock(r.positionMs)}까지 봄"; r?.done == true -> "다 봄"; else -> "" },
                ).filter { it.isNotBlank() }.joinToString(" · "),
                r?.fraction ?: 0f, channel = n.channel,
            )
        })
        refreshState()
    }

    private fun refreshState() {
        val c = controller ?: return
        val audio = current()?.isAudio == true
        playerView.keepScreenOn = c.isPlaying && !audio
        btnPip.isVisible = pipSupported() && !audio
        refreshEnd()
        refreshSleep()
        updatePipParams()
    }

    private fun refreshEnd() {
        val c = controller ?: return
        val show = !inPip && atEnd(c)
        if (show != endCard.isVisible) {
            endCard.isVisible = show
            if (show) playerView.hideController()
        }
        endNext.isVisible = c.hasNextMediaItem()
        topBar.isVisible = !inPip && (controlsVisible || show)
    }

    private fun showMenu(anchor: View, v: SavedVideo, inQueue: Boolean) {
        val pm = PopupMenu(this, anchor)
        if (inQueue) pm.menu.add(0, 1, 0, "이 영상 보기") else pm.menu.add(0, 2, 0, "처음부터 보기")
        pm.menu.add(0, 3, 1, "다른 앱으로 열기")
        pm.menu.add(0, 4, 2, "파일 보내기")
        pm.menu.add(0, 5, 3, if (v.isAudio) "음악 앱에 복사" else "갤러리에 복사")
        pm.menu.add(0, 6, 4, "유튜브에서 보기")
        if (inQueue) pm.menu.add(0, 7, 5, "삭제")
        pm.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> playFromQueue(v)
                2 -> replay()
                3 -> { controller?.pause(); VideoActions.openExternal(this, v) }
                4 -> { controller?.pause(); VideoActions.shareFile(this, v) }
                5 -> VideoActions.copyToGallery(this, v)
                6 -> { VideoActions.openInYouTube(this, v.videoId); finish() }
                7 -> VideoActions.confirmDelete(this, listOf(v))
            }
            true
        }
        pm.show()
    }

    private fun chooseSpeed() {
        val values = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
        MaterialAlertDialogBuilder(this)
            .setTitle("재생 속도")
            .setSingleChoiceItems(
                values.map { if (it == 1f) "보통" else Fmt.speed(it) }.toTypedArray(), values.indexOfFirst { it == prefs.speed },
            ) { d, i ->
                controller?.setPlaybackSpeed(values[i])
                d.dismiss()
            }
            .show()
    }

    private fun chooseSleep() {
        val minutes = intArrayOf(0, 15, 30, 45, 60, 90)
        val names = minutes.map { if (it == 0) "끄기" else if (it < 60) "${it}분 뒤" else if (it == 60) "1시간 뒤" else "1시간 30분 뒤" } + "이 영상이 끝나면"
        MaterialAlertDialogBuilder(this)
            .setTitle("취침 타이머")
            .setItems(names.toTypedArray()) { _, i ->
                PlaybackService.sleepAtEnd = i == minutes.size
                PlaybackService.sleepAt =
                    if (i in 1 until minutes.size) System.currentTimeMillis() + minutes[i] * 60_000L else 0L
                refreshSleep()
            }
            .show()
    }

    private fun refreshSleep() {
        val left = PlaybackService.sleepAt - System.currentTimeMillis()
        chipSleep.text = when {
            PlaybackService.sleepAtEnd -> "영상 끝나면 멈춤"
            left > 0 -> "${left / 60_000 + 1}분 뒤 멈춤"
            else -> "취침 타이머"
        }
    }

    // ---------------- 영상 조작 ----------------

    private var speeding = false
    private var seekSide = 0
    private var seekSum = 0
    private var seekAt = 0L
    private var tapUsed = false
    private val hideSeek = Runnable { seekLeft.isInvisible = true; seekRight.isInvisible = true }
    private val hideHint = Runnable { topHint.isVisible = false }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPlayerView() {
        // 소리만 저장한 영상은 그림이 없으니 썸네일을 깔아 준다 (조작 버튼보다 아래)
        cover = ImageView(this).apply { alpha = 0.85f; isVisible = false }
        playerView.overlayFrameLayout?.addView(
            cover, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        playerView.setFullscreenButtonClickListener { toggleFullscreen() }
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { vis ->
            controlsVisible = vis == View.VISIBLE
            topBar.isVisible = !inPip && (controlsVisible || endCard.isVisible)
        })

        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                // 두 번 톡톡 한 다음 계속 누르면 10초씩 더 간다
                tapUsed = seekSide != 0 && side(e.x) == seekSide && SystemClock.uptimeMillis() - seekAt < 700
                if (tapUsed) seek(seekSide)
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (tapUsed) return true
                if (playerView.isControllerFullyVisible) playerView.hideController() else playerView.showController()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val s = side(e.x)
                if (s == 0) controller?.run { if (isPlaying) pause() else play() } else seek(s)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                val c = controller ?: return
                if (!c.isPlaying) return
                speeding = true
                c.setPlaybackSpeed(maxOf(2f, prefs.speed))
                hint("2배속으로 보는 중", 0)
            }
        })
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var total = 1f
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean { total = 1f; return isFull }
            override fun onScale(d: ScaleGestureDetector): Boolean { total *= d.scaleFactor; return true }
            override fun onScaleEnd(d: ScaleGestureDetector) {
                if (total > 1.1f) fill(true) else if (total < 0.9f) fill(false)
            }
        })
        playerView.setOnTouchListener { _, e ->
            pinch.onTouchEvent(e)
            if (e.pointerCount == 1) taps.onTouchEvent(e)
            if (speeding && (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL)) {
                controller?.setPlaybackSpeed(prefs.speed)
                speeding = false
                topHint.isVisible = false
            }
            true
        }
    }

    /** 왼쪽 -1, 가운데 0, 오른쪽 1 */
    private fun side(x: Float): Int = if (x < playerView.width * 0.38f) -1 else if (x > playerView.width * 0.62f) 1 else 0

    private fun seek(side: Int) {
        val c = controller ?: return
        val now = SystemClock.uptimeMillis()
        seekSum = if (side == seekSide && now - seekAt < 900) seekSum + 10 else 10
        seekSide = side
        seekAt = now
        if (side < 0) c.seekBack() else c.seekForward()
        seekLeft.isInvisible = side > 0
        seekRight.isInvisible = side < 0
        (if (side < 0) seekLeft else seekRight).text = if (side < 0) "◀◀ ${seekSum}초" else "${seekSum}초 ▶▶"
        handler.removeCallbacks(hideSeek)
        handler.postDelayed(hideSeek, 700)
    }

    private fun hint(text: String, ms: Long) {
        topHint.text = text
        topHint.isVisible = true
        handler.removeCallbacks(hideHint)
        if (ms > 0) handler.postDelayed(hideHint, ms)
    }

    private fun fill(on: Boolean) {
        playerView.resizeMode =
            if (on) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
        hint(if (on) "화면에 꽉 채움" else "원래 비율", 900)
    }

    // ---------------- 전체 화면 ----------------

    private fun toggleFullscreen() {
        if (isFull) {
            forcedFull = false
            if (landscape && !tablet) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            val s = controller?.videoSize
            val tall = s != null && s.height > s.width   // 쇼츠처럼 세로로 긴 영상은 세운 채로 꽉 차게
            if (tall || tablet || isInMultiWindowMode) forcedFull = true
            else requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        applyLayout()
    }

    /** 전체 화면 버튼으로 방향을 고정한 뒤 휴대폰을 실제로 그 방향으로 돌리면 고정을 푼다 */
    private val tilt by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(deg: Int) {
                if (deg == ORIENTATION_UNKNOWN || requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) return
                val sideways = deg in 60..120 || deg in 240..300
                val upright = deg >= 330 || deg <= 30
                val same = if (requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) upright else sideways
                val autoRotate = Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
                if (same && autoRotate) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLayout()
    }

    private fun applyLayout() {
        val full = isFull
        val w = root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val h = root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val side = if (full) 0 else bars.left + bars.right
        val boxHeight = if (full) ViewGroup.LayoutParams.MATCH_PARENT else {
            val s = controller?.videoSize
            val natural = if (s != null && s.width > 0 && s.height > 0) (w - side) * s.height / s.width else 0
            // 세로로 긴 영상은 조금 더 크게, 그래도 화면의 절반까지만
            natural.coerceIn((w - side) * 9 / 16, maxOf((w - side) * 9 / 16, h / 2)).coerceAtMost(h * 6 / 10)
        }
        if (box.layoutParams.height != boxHeight) box.updateLayoutParams { height = boxHeight }
        val strip = if (full) 0 else bars.top
        if (statusStrip.layoutParams.height != strip) statusStrip.updateLayoutParams { height = strip }
        list.isVisible = !full
        list.updatePadding(bottom = bars.bottom + (16 * resources.displayMetrics.density).toInt())
        root.updatePadding(left = if (full) 0 else bars.left, right = if (full) 0 else bars.right)
        root.setBackgroundColor(
            if (full) 0xFF000000.toInt()
            else com.google.android.material.color.MaterialColors.getColor(root, android.R.attr.colorBackground)
        )
        // 전체 화면에서 카메라 구멍이나 둥근 모서리에 버튼이 가리지 않게
        val padL = if (full && !inPip) bars.left else 0
        val padR = if (full && !inPip) bars.right else 0
        playerView.findViewById<View>(androidx.media3.ui.R.id.exo_controller)?.updatePadding(left = padL, right = padR)
        topBar.updatePadding(left = padL, right = padR, top = if (full && !inPip) bars.top else 0)
        topTitle.isInvisible = !full

        if (shownFull != full) {
            shownFull = full
            val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            WindowInsetsControllerCompat(window, window.decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (full && !inPip) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = !full && !night
            }
            if (!full) playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        playerView.setFullscreenButtonState(full)
    }

    // ---------------- 작은 창(PiP) ----------------

    private fun pipSupported() =
        Build.VERSION.SDK_INT >= 26 && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun canAutoPip(): Boolean {
        val c = controller ?: return false
        return prefs.autoPip && c.isPlaying && current()?.isAudio == false && !isFinishing
    }

    @RequiresApi(26)
    private fun pipParams(): PictureInPictureParams {
        val s = controller?.videoSize
        val ratio = if (s != null && s.width > 0 && s.height > 0) s.width.toFloat() / s.height else 16f / 9
        val b = PictureInPictureParams.Builder()
            .setAspectRatio(Rational((ratio.coerceIn(0.42f, 2.38f) * 1000).toInt(), 1000))
        val r = Rect()
        if (playerView.getGlobalVisibleRect(r)) b.setSourceRectHint(r)
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(canAutoPip()).setSeamlessResizeEnabled(true)
        return b.build()
    }

    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT >= 31 && pipSupported()) {
            try { setPictureInPictureParams(pipParams()) } catch (_: Exception) {}
        }
    }

    private fun enterPip() {
        if (!pipSupported() || Build.VERSION.SDK_INT < 26) return
        try { enterPictureInPictureMode(pipParams()) } catch (_: Exception) {}
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT in 26..30 && canAutoPip()) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        playerView.useController = !inPip
        if (inPip) topBar.isVisible = false
        shownFull = null
        applyLayout()
        refreshEnd()
        // 작은 창의 X를 눌러 닫았으면 재생도 끝낸다
        if (!inPip && lifecycle.currentState == Lifecycle.State.CREATED) {
            PlaybackService.close()
            finish()
        }
    }

    companion object {
        private const val EXTRA_KEY = "key"
        private const val EXTRA_QUEUE = "queue"

        /**
         * queue = 화면에 보이던 순서의 영상들 (지금 영상 포함).
         * 그 뒤로는 앞쪽에 남은 영상, 보관함의 안 본 영상 순으로 이어서 [다음 영상]이 비지 않게 한다.
         */
        fun start(ctx: Context, v: SavedVideo, queue: List<SavedVideo> = listOf(v)) {
            val i = queue.indexOfFirst { it.key == v.key }.coerceAtLeast(0)
            val before = queue.subList((i - 20).coerceAtLeast(0), i)
            val after = queue.drop(i + 1).take(150)
            val used = (after + v).mapTo(HashSet()) { it.key }
            val hist = History.snapshot()
            val more = (queue.take(i) + Library.all().sortedByDescending { it.savedAt }).filter {
                val r = hist[it.key]
                it.isAudio == v.isAudio && (it.isAudio || r == null || !r.done || r.partial) && used.add(it.key)
            }.take(150 - after.size)
            ctx.startActivity(
                Intent(ctx, PlayerActivity::class.java)
                    .putExtra(EXTRA_KEY, v.key)
                    .putStringArrayListExtra(EXTRA_QUEUE, ArrayList((before + v + after + more).map { it.key }))
            )
        }
    }
}
