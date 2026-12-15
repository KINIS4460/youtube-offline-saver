package com.ytsaver.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class MainActivity : AppCompatActivity() {
    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private lateinit var pageProgress: ProgressBar
    private lateinit var bottomArea: View
    private lateinit var fab: ExtendedFloatingActionButton
    private lateinit var fabLibrary: ExtendedFloatingActionButton
    private lateinit var card: MaterialCardView
    private lateinit var cardHeadline: TextView
    private lateinit var cardTitle: TextView
    private lateinit var cardProgress: ProgressBar
    private lateinit var btnSave: MaterialButton
    private lateinit var btnOptions: MaterialButton
    private lateinit var fullscreen: FrameLayout
    private lateinit var offlineBox: View
    private lateinit var prefs: Prefs

    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private var imeVisible = false
    private var navBarBottom = 0

    private var videoId: String? = null
    private var videoTitle: String? = null
    private var dismissedFor: String? = null
    /** 유튜브 화면을 보고 있는지. 구글 로그인 화면에서는 버튼들을 숨긴다 */
    private var onSite = true
    /** 추천 영상을 받으려고 로그인하러 갔으면, 로그인하고 돌아왔을 때 저장 메뉴를 다시 연다 */
    private var pendingBatch = false
    private var sheet: BottomSheetDialog? = null
    private var refreshSheet: () -> Unit = {}
    private var saveAction: () -> Unit = {}
    private var feedJob: Job? = null
    private var afterStoragePermission: (() -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private val changeListener: () -> Unit = { refreshUi() }

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val storagePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val next = afterStoragePermission
            afterStoragePermission = null
            if (granted) next?.invoke()
            else toast("저장 권한이 있어야 앱 폴더에 저장할 수 있어요")
        }

    private val guide = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        when (r.data?.getStringExtra(GuideActivity.CHOICE)) {
            GuideActivity.BATCH -> if (loggedIn()) showOptions() else goLogin(batch = true)
            GuideActivity.IMPORT -> startActivity(Intent(this, LibraryActivity::class.java).putExtra(LibraryActivity.EXTRA_IMPORT, true))
        }
    }

    /** 유튜브 화면은 주소가 페이지 이동 없이 바뀌기도 해서 1초마다 한 번 더 확인 */
    private val poll = object : Runnable {
        override fun run() {
            onUrlChanged(web.url)
            // 인터넷이 다시 연결되면 알아서 새로 연다
            if (offlineBox.isVisible && Net.online(this@MainActivity) && SystemClock.uptimeMillis() - lastRetry > 5000) retry()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        prefs = Prefs.get(this)

        root = findViewById(R.id.root)
        web = findViewById(R.id.web)
        pageProgress = findViewById(R.id.pageProgress)
        bottomArea = findViewById(R.id.bottomArea)
        fab = findViewById(R.id.fab)
        fabLibrary = findViewById(R.id.fabLibrary)
        card = findViewById(R.id.saveCard)
        cardHeadline = findViewById(R.id.cardHeadline)
        cardTitle = findViewById(R.id.cardTitle)
        cardProgress = findViewById(R.id.cardProgress)
        btnSave = findViewById(R.id.btnSave)
        btnOptions = findViewById(R.id.btnOptions)
        fullscreen = findViewById(R.id.fullscreen)
        offlineBox = findViewById(R.id.offlineBox)

        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = false

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            web.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                topMargin = bars.top
                bottomMargin = maxOf(bars.bottom, ime.bottom)
            }
            pageProgress.updateLayoutParams<ViewGroup.MarginLayoutParams> { topMargin = bars.top }
            offlineBox.updatePadding(top = bars.top, bottom = bars.bottom)
            navBarBottom = bars.bottom
            refreshUi()
            insets
        }

        setupWebView()

        btnSave.setOnClickListener { saveAction() }
        btnOptions.setOnClickListener { showOptions() }
        findViewById<ImageButton>(R.id.cardClose).setOnClickListener {
            if (videoId == null) prefs.homeCardClosed = true else dismissedFor = videoId
            refreshUi()
        }
        fab.setOnClickListener { showOptions() }
        fabLibrary.setOnClickListener { openLibrary() }
        findViewById<View>(R.id.offlineLibrary).setOnClickListener { openLibrary() }
        findViewById<View>(R.id.offlineRetry).setOnClickListener { retry() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    customView != null -> hideCustomView()
                    web.canGoBack() -> web.goBack()
                    else -> finish()
                }
            }
        })

        if (savedInstanceState != null) {
            pendingBatch = savedInstanceState.getBoolean("pendingBatch")
            web.restoreState(savedInstanceState)
        } else {
            val shared = urlFromIntent(intent)
            web.loadUrl(shared ?: HOME_URL)
            if (shared == null) {
                if (!prefs.guideDone) openGuide()
                // 비행기처럼 인터넷이 없는 곳에서 켜면 저장한 영상부터 보여준다
                else if (!Net.online(this) && Library.all().isNotEmpty()) openLibrary()
            }
        }

        // 지난번에 다 못 받은 영상이 있으면 이어서 받기
        if (DownloadManager.isActive()) DownloadManager.startService(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        urlFromIntent(intent)?.let { web.loadUrl(it) }
    }

    private fun urlFromIntent(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND) return null
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return null
        val url = Regex("https?://\\S+").find(text)?.value ?: return null
        val id = YtUrl.videoId(url)
        return if (id != null) "https://m.youtube.com/watch?v=$id" else if (YtUrl.isYouTube(url)) url else null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("pendingBatch", pendingBatch)
        web.saveState(outState)
    }

    override fun onStart() {
        super.onStart()
        DownloadManager.listeners.add(changeListener)
        Library.listeners.add(changeListener)
        Engine.listeners.add(changeListener)
        handler.post(poll)
        refreshUi()
    }

    override fun onStop() {
        DownloadManager.listeners.remove(changeListener)
        Library.listeners.remove(changeListener)
        Engine.listeners.remove(changeListener)
        handler.removeCallbacks(poll)
        CookieManager.getInstance().flush()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
        refreshSheet()
    }

    override fun onPause() {
        web.onPause()
        super.onPause()
    }

    // ---------------- WebView ----------------

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        // 구글 로그인이 "안전하지 않은 브라우저"로 막히지 않도록 일반 크롬처럼 보이게 한다
        s.userAgentString = s.userAgentString
            .replace("; wv", "")
            .replace(Regex("Version/\\d+(\\.\\d+)*\\s"), "")
        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(s, emptySet())
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                return when (u.scheme) {
                    "http", "https" -> false
                    "intent" -> {
                        val fb = try {
                            Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME).getStringExtra("browser_fallback_url")
                        } catch (e: Exception) {
                            null
                        }
                        if (fb != null && fb.startsWith("http")) view.loadUrl(fb)
                        else if (request.hasGesture()) stayHere()
                        true
                    }
                    else -> { // 유튜브 앱 열기 같은 링크는 무시하고 이 앱 안에 머문다
                        if (request.hasGesture()) stayHere()
                        true
                    }
                }
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                loadFailed = false
                onUrlChanged(url)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame) return
                loadFailed = true
                offlineBox.isVisible = true
                refreshUi()
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                onUrlChanged(url)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (offlineBox.isVisible != loadFailed) {
                    offlineBox.isVisible = loadFailed
                    refreshUi()
                }
                onUrlChanged(url)
                CookieManager.getInstance().flush()
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                pageProgress.isVisible = newProgress < 100
                pageProgress.progress = newProgress
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) {
                    callback.onCustomViewHidden(); return
                }
                customView = view
                customCallback = callback
                fullscreen.addView(view, FrameLayout.LayoutParams(-1, -1))
                fullscreen.isVisible = true
                val c = WindowInsetsControllerCompat(window, window.decorView)
                c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                c.hide(WindowInsetsCompat.Type.systemBars())
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                refreshUi()
            }

            override fun onHideCustomView() {
                hideCustomView()
            }
        }
    }

    private var loadFailed = false
    private var lastRetry = 0L

    private fun retry() {
        lastRetry = SystemClock.uptimeMillis()
        web.reload()
    }

    private fun openLibrary() = startActivity(Intent(this, LibraryActivity::class.java))

    private fun openGuide() = guide.launch(Intent(this, GuideActivity::class.java))

    private fun cookie(): String? = CookieManager.getInstance().getCookie("https://www.youtube.com")

    private fun loggedIn() = YouTubeFeed.isLoggedIn(cookie())

    private fun goLogin(batch: Boolean) {
        pendingBatch = batch
        // 이미 로그인돼 있으면 계정 고르는 화면, 아니면 로그인 화면
        web.loadUrl(if (loggedIn()) SWITCH_URL else LOGIN_URL)
        toast("구글 계정으로 로그인해 주세요. 비밀번호는 이 앱에 저장되지 않아요")
    }

    private fun hideCustomView() {
        val v = customView ?: return
        fullscreen.removeView(v)
        fullscreen.isVisible = false
        customView = null
        customCallback?.onCustomViewHidden()
        customCallback = null
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        refreshUi()
    }

    /** 유튜브 화면의 [앱 열기], [YouTube 앱에서 보기]를 눌렀을 때 */
    private fun stayHere() {
        Toast.makeText(this, "여기서 바로 보고 저장할 수 있어요. 안내창이 떠 있으면 ✕를 눌러 닫아 주세요", Toast.LENGTH_LONG).show()
    }

    private fun onUrlChanged(url: String?) {
        val site = url.isNullOrEmpty() || YtUrl.isYouTube(url)
        val id = YtUrl.videoId(url)
        if (id != videoId || site != onSite) {
            val newVideo = id != videoId
            onSite = site
            videoId = id
            if (newVideo) videoTitle = null
            if (newVideo && id != null) {
                Watched.add(id)
                fetchTitle(id)
            }
            refreshUi()
        }
        if (pendingBatch && site && !url.isNullOrEmpty() && loggedIn()) {
            pendingBatch = false
            toast("로그인됐어요! 몇 개 받을지 고르고 [다운로드]를 누르세요")
            showOptions()
        }
    }

    private fun fetchTitle(id: String) {
        lifecycleScope.launch {
            val t = withContext(Dispatchers.IO) {
                try {
                    val target = URLEncoder.encode("https://www.youtube.com/watch?v=$id", "UTF-8")
                    val c = URL("https://www.youtube.com/oembed?format=json&url=$target").openConnection() as HttpURLConnection
                    c.connectTimeout = 10000; c.readTimeout = 10000
                    c.inputStream.bufferedReader().use { JSONObject(it.readText()).optString("title") }
                } catch (e: Exception) {
                    null
                }
            }
            if (videoId == id) {
                videoTitle = t?.takeIf { it.isNotBlank() }
                    ?: web.title?.removeSuffix(" - YouTube")?.takeIf { it.isNotBlank() && it != "YouTube" }
                refreshUi()
            }
        }
    }

    // ---------------- 화면 갱신 ----------------

    private fun refreshUi() {
        if (!::card.isInitialized) return
        val dm = DownloadManager
        val active = dm.isActive()
        val id = videoId

        // 유튜브 아래쪽 탭 메뉴(홈/Shorts/나)를 가리지 않도록 그 위에 띄운다. 영상 화면에는 탭 메뉴가 없다.
        bottomArea.updatePadding(bottom = navBarBottom + dp(if (id != null) 12 else 58))
        val showBottom = customView == null && !imeVisible && !offlineBox.isVisible && onSite
        bottomArea.isVisible = showBottom
        // 아직 하나도 안 받아 본 사람에게는 홈 화면에서도 무엇을 하면 되는지 알려 준다
        val welcome = id == null && !active && !prefs.homeCardClosed && Library.all().isEmpty()
        val show = showBottom && (welcome || id != null && dismissedFor != id)
        card.isVisible = show

        fabLibrary.text = when {
            dm.waiting == Net.WAIT_WIFI -> "와이파이 기다리는 중"
            dm.waiting != null -> "인터넷 기다리는 중"
            active -> {
                val total = dm.totalInSession()
                val pct = dm.overallPercent().toInt().coerceIn(0, 100)
                if (total > 1) "받는 중 ${dm.finishedCount()}/$total · $pct%" else "받는 중 $pct%"
            }
            else -> "저장한 영상"
        }
        // 카드에 같은 버튼이 있으면 숨기고, 받는 중이면 자리가 좁으니 그림만
        fab.isVisible = !show
        if (active) fab.shrink() else fab.extend()
        if (!show) return

        btnOptions.isVisible = !welcome
        btnSave.setIconResource(R.drawable.ic_download)
        cardTitle.maxLines = if (welcome) 4 else 2
        cardProgress.isVisible = false
        if (welcome || id == null) {
            cardHeadline.text = "무엇을 받을까요?"
            cardTitle.text = Words.keep("보고 싶은 영상을 열면 이 자리에 [저장] 버튼이 나와요.\n내 추천 영상을 한 번에 여러 개 받을 수도 있어요.")
            btnSave.text = "추천 영상 한 번에 받기"
            saveAction = { showOptions() }
            return
        }

        cardTitle.text = videoTitle ?: "영상 정보 불러오는 중…"
        val goLibrary = { openLibrary() }
        val mine = dm.progressOf(id)
        when {
            mine != null -> {
                cardHeadline.text = "저장하는 중… ${mine.percent.toInt()}%"
                cardProgress.isVisible = true
                cardProgress.progress = (mine.percent * 10).toInt()
                btnSave.text = "진행 상황 보기"
                btnSave.icon = null
                saveAction = goLibrary
            }
            dm.isQueued(id) -> {
                cardHeadline.text = when (dm.waiting) {
                    null -> "곧 받을 거예요 (순서 기다리는 중)"
                    Net.WAIT_WIFI -> "와이파이에 연결되면 받을게요"
                    else -> "인터넷에 연결되면 받을게요"
                }
                btnSave.text = "진행 상황 보기"
                btnSave.icon = null
                saveAction = goLibrary
            }
            Library.containsAny(id) -> {
                val v = Library.find(id)!!
                cardHeadline.text = "✓ 저장한 영상이에요 (${Prefs.qualityLabel(v.quality)})"
                btnSave.text = if (v.isAudio) "앱에서 듣기" else "앱에서 보기"
                btnSave.setIconResource(R.drawable.ic_play)
                saveAction = { PlayerActivity.start(this, v) }
            }
            else -> {
                cardHeadline.text = "이 영상을 저장할까요?"
                btnSave.text = "저장 (${Prefs.qualityLabel(prefs.quality)})"
                saveAction = { saveCurrent() }
            }
        }
    }

    // ---------------- 저장 ----------------

    private fun withPermissions(then: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 33 && !prefs.askedNotif &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            prefs.askedNotif = true
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT < 30 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            afterStoragePermission = then
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        then()
    }

    /** 와이파이에서만 받기인데 지금 모바일 데이터면 어떻게 할지 물어본다 */
    private fun withNetwork(then: (mobile: Boolean) -> Unit) {
        if (Net.waitReason(this) != Net.WAIT_WIFI) return then(false)
        MaterialAlertDialogBuilder(this)
            .setTitle("와이파이에 연결돼 있지 않아요")
            .say(
                "지금 받으면 모바일 데이터를 써서 요금이 나올 수 있어요.\n\n" +
                    "[와이파이에서 받기]를 누르면 목록에 넣어 두고, 와이파이에 연결되면 알아서 받아요."
            )
            .setPositiveButton("와이파이에서 받기") { _, _ -> then(false) }
            .setNegativeButton("지금 받기") { _, _ -> then(true) }
            .show()
    }

    private fun saveCurrent(replace: Boolean = false) {
        val id = videoId ?: return
        val title = videoTitle ?: ""
        withPermissions {
            withNetwork { mobile ->
                val added = DownloadManager.enqueue(this, listOf(FeedItem(id, title)), prefs.quality, false, replace, mobile)
                toast(
                    if (added == 0) "이미 저장했거나 받는 중인 영상이에요"
                    else when (Net.waitReason(this)) {
                        null -> "저장을 시작했어요. 다른 영상을 보거나 화면을 꺼도 돼요"
                        Net.WAIT_WIFI -> "와이파이에 연결되면 받을게요"
                        else -> "인터넷에 연결되면 받을게요"
                    }
                )
                refreshUi()
            }
        }
    }

    // ---------------- 저장 메뉴 ----------------

    /** 한 번에 받을 때 필요한 대략적인 용량 */
    private fun batchBytes(count: Int, q: String): Long =
        (count * (if (prefs.skipLong) 12.0 else 16.0) * Prefs.mbPerMinute(q) * 1048576).toLong()

    /** 아직 개수를 고른 적이 없으면 남은 공간의 절반을 넘지 않는 만큼만 권한다 */
    private fun batchCount(): Int {
        if (prefs.batchCount > 0) return prefs.batchCount
        val free = MediaSaver.freeBytes(this)
        return listOf(100, 50, 30).firstOrNull { free < 0 || batchBytes(it, prefs.quality) * 2 < free } ?: 10
    }

    private fun gb(bytes: Long): String {
        val g = bytes / 1073741824.0
        return if (g >= 10) "${g.toInt()}GB" else "%.1fGB".format(g)
    }

    private fun showOptions() {
        if (sheet?.isShowing == true) return
        val d = BottomSheetDialog(this)
        sheet = d
        val v = layoutInflater.inflate(R.layout.sheet_options, null)
        d.setContentView(v)
        d.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        d.behavior.skipCollapsed = true

        val logged = loggedIn()
        val hasVideo = videoId != null
        v.findViewById<TextView>(R.id.sheetTitle).text = if (hasVideo) "저장 메뉴" else "추천 영상 한 번에 받기"
        v.findViewById<View>(R.id.sectionThis).isVisible = hasVideo
        v.findViewById<View>(R.id.batchTitle).isVisible = hasVideo   // 영상 화면이 아니면 맨 위 제목이 같은 말이다
        v.findViewById<TextView>(R.id.batchLogin).apply { isVisible = !logged; text = Words.keep(text) }
        v.findViewById<TextView>(R.id.thisTitle).apply { text = videoTitle ?: ""; isVisible = text.isNotEmpty() }

        val qualityIds = mapOf(
            R.id.q2160 to "2160", R.id.q1440 to "1440", R.id.q1080 to "1080", R.id.q720 to "720", R.id.q480 to "480", R.id.q360 to "360", R.id.qAudio to "audio",
        )
        val countIds = mapOf(R.id.c10 to 10, R.id.c30 to 30, R.id.c50 to 50, R.id.c100 to 100, R.id.c200 to 200)
        val qGroup = v.findViewById<ChipGroup>(R.id.qualityGroup)
        val cGroup = v.findViewById<ChipGroup>(R.id.countGroup)
        val btnThis = v.findViewById<MaterialButton>(R.id.btnSaveThis)
        val btnHome = v.findViewById<MaterialButton>(R.id.btnHome)
        val btnRelated = v.findViewById<MaterialButton>(R.id.btnRelated)
        val batchHint = v.findViewById<TextView>(R.id.batchHint)
        val qualityHint = v.findViewById<TextView>(R.id.qualityHint)
        val batteryRow = v.findViewById<View>(R.id.batteryRow)
        val normalHint = batchHint.currentTextColor
        btnRelated.isVisible = hasVideo

        fun savedThis() = videoId?.let { Library.byKey(SavedVideo.keyOf(it, prefs.quality == "audio")) }
        fun labels() {
            val q = prefs.quality
            val name = Prefs.qualityLabel(q)
            val c = batchCount()
            qualityHint.text = Words.keep(
                "${Prefs.qualityHint(q)} · 10분에 약 ${Prefs.tenMinutes(q)}" +
                    (if (q == "2160" || q == "1440") "\n$name 화질이 없는 영상은 있는 것 중 가장 좋은 화질로 받아요" else "")
            )
            val saved = savedThis()
            btnThis.text = when {
                saved == null -> "이 영상 저장 ($name)"
                saved.isAudio -> "소리만 다시 받기"
                else -> "$name 화질로 다시 받기 (지금 ${Prefs.qualityLabel(saved.quality)})"
            }
            btnHome.label(if (logged) "추천 영상 ${c}개 다운로드" else "로그인하고 추천 영상 ${c}개 다운로드")
            btnRelated.label("이 영상과 비슷한 영상 ${c}개 다운로드")

            val need = batchBytes(c, q)
            val free = MediaSaver.freeBytes(this)
            val short = free in 0..need
            batchHint.text = (if (short) "⚠ 공간이 모자랄 수 있어요. 개수를 줄이거나 화질을 낮춰 보세요\n" else "") +
                (if (q == "2160" || q == "1440") "많으면 " else "약 ") + "${gb(need)} 필요" +
                (if (free >= 0) " · 남은 공간 ${gb(free)}" else "")
            batchHint.setTextColor(if (short) ContextCompat.getColor(this, R.color.brand) else normalHint)
            if (cGroup.checkedChipId != countIds.entries.firstOrNull { it.value == c }?.key)
                countIds.entries.firstOrNull { it.value == c }?.let { cGroup.check(it.key) }
        }
        qGroup.check(qualityIds.entries.firstOrNull { it.value == prefs.quality }?.key ?: R.id.q720)
        labels()
        qGroup.setOnCheckedStateChangeListener { _, ids ->
            ids.firstOrNull()?.let { qualityIds[it] }?.let { prefs.quality = it; labels(); refreshUi() }
        }
        // 사람이 직접 고른 것만 기억한다 (남은 공간에 맞춰 정해 준 개수는 화질을 바꾸면 다시 정한다)
        for ((chip, n) in countIds) v.findViewById<View>(chip).setOnClickListener { prefs.batchCount = n; labels() }

        // 자세한 설정
        val more = v.findViewById<View>(R.id.moreBox)
        val btnMore = v.findViewById<MaterialButton>(R.id.btnMore)
        btnMore.setOnClickListener {
            more.isVisible = !more.isVisible
            btnMore.text = if (more.isVisible) "자세한 설정 닫기" else "자세한 설정"
            btnMore.setIconResource(if (more.isVisible) R.drawable.ic_up else R.drawable.ic_down)
            if (more.isVisible) (v as NestedScrollView).postDelayed({ v.smoothScrollBy(0, dp(320)) }, 120)
        }
        v.findViewById<MaterialCheckBox>(R.id.wifiOnly).apply {
            isChecked = prefs.wifiOnly
            setOnCheckedChangeListener { _, b ->
                prefs.wifiOnly = b
                DownloadManager.startService(this@MainActivity)   // 받는 중이거나 기다리는 중이면 바로 반영
            }
        }
        v.findViewById<MaterialCheckBox>(R.id.skipLong).apply {
            isChecked = prefs.skipLong
            setOnCheckedChangeListener { _, b -> prefs.skipLong = b; labels() }
        }
        v.findViewById<MaterialCheckBox>(R.id.skipWatched).apply {
            isChecked = prefs.skipWatched
            setOnCheckedChangeListener { _, b -> prefs.skipWatched = b }
        }
        val parIds = mapOf(R.id.par1 to 1, R.id.par2 to 2, R.id.par3 to 3, R.id.par4 to 4, R.id.par6 to 6)
        val pGroup = v.findViewById<ChipGroup>(R.id.parallelGroup)
        pGroup.check(parIds.entries.firstOrNull { it.value == prefs.parallel }?.key ?: R.id.par4)
        pGroup.setOnCheckedStateChangeListener { _, ids ->
            ids.firstOrNull()?.let { parIds[it] }?.let {
                prefs.parallel = it
                // 받는 중이면 바로 반영 (늘리면 바로 더 받고, 줄이면 하나 끝날 때마다 줄어듦)
                DownloadManager.startService(this)
            }
        }
        v.findViewById<TextView>(R.id.loginStatus).text = if (logged) "유튜브에 로그인돼 있어요" else "유튜브에 로그인하지 않았어요"
        v.findViewById<MaterialButton>(R.id.btnLogin).apply {
            text = if (logged) "계정 바꾸기" else "로그인"
            setOnClickListener { d.dismiss(); goLogin(batch = false) }
        }
        v.findViewById<View>(R.id.btnGuide).setOnClickListener { d.dismiss(); openGuide() }
        val engineStatus = v.findViewById<TextView>(R.id.engineStatus)
        engineStatus.text = Engine.message
        v.findViewById<MaterialButton>(R.id.btnUpdate).setOnClickListener { btn ->
            btn.isEnabled = false
            engineStatus.text = "최신 버전인지 확인하는 중…"
            lifecycleScope.launch {
                val r = withContext(Dispatchers.IO) {
                    try {
                        Engine.forceUpdate(this@MainActivity)
                    } catch (e: Exception) {
                        "업데이트하지 못했어요: ${e.message}"
                    }
                }
                engineStatus.text = r
                btn.isEnabled = true
            }
        }

        v.findViewById<View>(R.id.btnBattery).setOnClickListener { Battery.request(this) }
        refreshSheet = { batteryRow.isVisible = !Battery.exempt(this) }   // 허용하고 돌아오면 바로 사라지게
        refreshSheet()
        d.setOnDismissListener { refreshSheet = {} }

        btnThis.setOnClickListener { d.dismiss(); saveCurrent(replace = savedThis() != null) }
        btnHome.setOnClickListener { d.dismiss(); if (logged) startFeed(home = true) else goLogin(batch = true) }
        btnRelated.setOnClickListener { d.dismiss(); startFeed(home = false) }
        d.show()
    }

    // ---------------- 여러 개 한 번에 받기 ----------------

    private fun startFeed(home: Boolean) {
        val srcId = videoId
        if (!home && srcId == null) return
        if (!Net.online(this)) {
            alert("인터넷에 연결돼 있지 않아요", "인터넷에 연결한 다음 다시 눌러 주세요.")
            return
        }
        val count = batchCount()
        val q = prefs.quality
        val need = batchBytes(count, q)
        val free = MediaSaver.freeBytes(this)
        val go = {
            withPermissions {
                withNetwork { mobile -> fetchAndEnqueue(home, srcId, cookie(), count, q, prefs.skipLong, prefs.skipWatched, mobile) }
            }
        }
        // 평소에는 묻지 않고 바로 시작하고, 공간이 모자랄 것 같을 때만 물어본다
        if (free < 0 || free > need) return go()
        MaterialAlertDialogBuilder(this)
            .setTitle("저장 공간이 모자랄 수 있어요")
            .say(
                "영상 ${count}개에 약 ${gb(need)}가 필요한데 ${gb(free)}가 남아 있어요.\n\n" +
                    "그대로 받으면 공간이 찰 때까지만 받고 멈춰요. 개수를 줄이거나 화질을 낮추면 더 좋아요."
            )
            .setPositiveButton("바꾸기") { _, _ -> showOptions() }
            .setNegativeButton("그대로 받기") { _, _ -> go() }
            .show()
    }

    private fun fetchAndEnqueue(
        home: Boolean, srcId: String?, cookie: String?, count: Int, q: String, skip: Boolean, skipWatched: Boolean,
        mobile: Boolean,
    ) {
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(if (home) "추천 영상을 고르고 있어요" else "비슷한 영상을 고르고 있어요")
            .say("${count}개 중 0개 찾았어요")
            .setCancelable(false)
            .setNegativeButton("취소") { _, _ -> feedJob?.cancel() }
            .show()
        feedJob = lifecycleScope.launch {
            try {
                val audio = q == "audio"
                var localWatched = 0
                val res = withContext(Dispatchers.IO) {
                    val accept = { id: String ->
                        if (skipWatched && Watched.contains(id)) { localWatched++; false }
                        else !Library.contains(id, audio) && !DownloadManager.isQueued(id)
                    }
                    val onP = { n: Int ->
                        runOnUiThread {
                            dlg.setMessage(if (n == YouTubeFeed.CHECKING_HISTORY) "이미 본 영상을 빼는 중…" else "${count}개 중 ${n}개 찾았어요")
                        }
                    }
                    if (home) YouTubeFeed.home(cookie, count, skip, skipWatched, accept, onP)
                    else YouTubeFeed.related(srcId!!, cookie, count, skip, skipWatched, accept, onP)
                }
                val list = res.items
                val watchedOut = res.skippedWatched + localWatched
                android.util.Log.i("Feed", "found=${list.size} watchedOut=$watchedOut (history/bar=${res.skippedWatched}, inApp=$localWatched)")
                dlg.dismiss()
                if (list.isEmpty()) {
                    alert(
                        "영상을 찾지 못했어요",
                        if (home) "유튜브 홈 화면에 추천 영상이 보이는지 확인해 주세요.\n(유튜브 시청 기록이 꺼져 있으면 홈에 추천이 나오지 않아요)"
                        else "이 영상의 비슷한 영상 목록이 비어 있어요.",
                    )
                    return@launch
                }
                val added = DownloadManager.enqueue(this@MainActivity, list, q, skip, mobile = mobile)
                prefs.homeCardClosed = true
                refreshUi()
                val waits = Net.waitReason(this@MainActivity) != null
                started(added, waits, buildString {
                    if (watchedOut > 0) append("\n이미 본 영상 ${watchedOut}개는 뺐어요.")
                    if (list.size < count) append("\n찾은 영상이 ${list.size}개뿐이에요.")
                })
            } catch (e: CancellationException) {
                dlg.dismiss()
            } catch (e: Exception) {
                dlg.dismiss()
                alert("목록을 가져오지 못했어요", e.message ?: e.toString())
            }
        }
    }

    // ---------------- 도우미 ----------------

    /** 여러 개 받기를 시작한 뒤: 이제 뭘 하면 되는지 알려 주고, 화면 꺼도 받기를 아직 허용 안 했으면 여기서 한 번 권한다 */
    private fun started(added: Int, waits: Boolean, extra: String) {
        val askBattery = !Battery.exempt(this) && !prefs.askedBattery
        val b = MaterialAlertDialogBuilder(this)
            .setTitle(if (waits) "와이파이에 연결되면 ${added}개를 받을게요" else "${added}개를 받기 시작했어요")
            .say(
                "다 받으면 알려 드릴게요. 받은 영상은 [저장한 영상]에서 바로 볼 수 있어요.$extra" +
                    if (askBattery) "\n\n화면을 끄거나 다른 앱을 써도 계속 받으려면 [계속 받기 허용]을 누르고, 다음 화면에서 [허용]을 눌러 주세요."
                    else "\n\n화면을 끄거나 다른 앱을 써도 계속 받아요."
            )
        if (askBattery) {
            prefs.askedBattery = true
            b.setPositiveButton("계속 받기 허용") { _, _ -> Battery.request(this) }
            b.setNegativeButton("나중에", null)
        } else {
            b.setPositiveButton("확인", null)
            b.setNegativeButton("저장한 영상 보기") { _, _ -> openLibrary() }
        }
        b.show()
    }

    private fun alert(title: String, msg: String) {
        MaterialAlertDialogBuilder(this).setTitle(title).say(msg).setPositiveButton("확인", null).show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val HOME_URL = "https://m.youtube.com/"
        const val LOGIN_URL =
            "https://accounts.google.com/ServiceLogin?service=youtube&hl=ko&continue=https%3A%2F%2Fm.youtube.com%2F"
        const val SWITCH_URL =
            "https://accounts.google.com/AccountChooser?service=youtube&hl=ko&continue=https%3A%2F%2Fm.youtube.com%2F"
    }
}

object YtUrl {
    private val patterns = listOf(
        Regex("[?&]v=([A-Za-z0-9_-]{11})"),
        Regex("/shorts/([A-Za-z0-9_-]{11})"),
        Regex("youtu\\.be/([A-Za-z0-9_-]{11})"),
        Regex("/live/([A-Za-z0-9_-]{11})"),
    )

    /** 구글 로그인 화면은 주소 뒤쪽에 youtube가 들어 있어도 유튜브가 아니라서 사이트 이름으로 확인한다 */
    fun isYouTube(url: String?): Boolean {
        val host = url?.let { Uri.parse(it).host }?.lowercase() ?: return false
        return host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com") && host != "accounts.youtube.com"
    }

    fun videoId(url: String?): String? {
        if (!isYouTube(url)) return null
        for (p in patterns) p.find(url!!)?.let { return it.groupValues[1] }
        return null
    }
}
