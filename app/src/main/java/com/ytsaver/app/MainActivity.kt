package com.ytsaver.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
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
    private lateinit var card: MaterialCardView
    private lateinit var cardHeadline: TextView
    private lateinit var cardTitle: TextView
    private lateinit var cardProgress: ProgressBar
    private lateinit var btnSave: MaterialButton
    private lateinit var btnOptions: MaterialButton
    private lateinit var fullscreen: FrameLayout
    private lateinit var prefs: Prefs

    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private var imeVisible = false
    private var navBarBottom = 0

    private var videoId: String? = null
    private var videoTitle: String? = null
    private var dismissedFor: String? = null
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
            else toast("저장 권한이 있어야 동영상 폴더에 저장할 수 있어요")
        }

    /** 유튜브 화면은 주소가 페이지 이동 없이 바뀌기도 해서 1초마다 한 번 더 확인 */
    private val poll = object : Runnable {
        override fun run() {
            onUrlChanged(web.url)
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
        card = findViewById(R.id.saveCard)
        cardHeadline = findViewById(R.id.cardHeadline)
        cardTitle = findViewById(R.id.cardTitle)
        cardProgress = findViewById(R.id.cardProgress)
        btnSave = findViewById(R.id.btnSave)
        btnOptions = findViewById(R.id.btnOptions)
        fullscreen = findViewById(R.id.fullscreen)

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
            navBarBottom = bars.bottom
            refreshUi()
            insets
        }

        setupWebView()

        btnSave.setOnClickListener { saveAction() }
        btnOptions.setOnClickListener { showOptions() }
        findViewById<ImageButton>(R.id.cardClose).setOnClickListener {
            dismissedFor = videoId
            refreshUi()
        }
        fab.setOnClickListener { showOptions() }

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
            web.restoreState(savedInstanceState)
        } else {
            web.loadUrl(urlFromIntent(intent) ?: HOME_URL)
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
                        true
                    }
                    else -> true // 유튜브 앱 열기 같은 링크는 무시하고 이 앱 안에 머문다
                }
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                onUrlChanged(url)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                onUrlChanged(url)
            }

            override fun onPageFinished(view: WebView, url: String?) {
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

    private fun onUrlChanged(url: String?) {
        val id = YtUrl.videoId(url)
        if (id != videoId) {
            videoId = id
            videoTitle = null
            if (id != null) Watched.add(id)
            if (id != null) fetchTitle(id)
            refreshUi()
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
        val pct = dm.overallPercent().toInt().coerceIn(0, 100)

        val id = videoId
        // 유튜브 아래쪽 탭 메뉴(홈/Shorts/나)를 가리지 않도록 그 위에 띄운다. 영상 화면에는 탭 메뉴가 없다.
        bottomArea.updatePadding(bottom = navBarBottom + dp(if (id != null) 12 else 58))
        val showBottom = customView == null && !imeVisible
        bottomArea.isVisible = showBottom
        val show = showBottom && id != null && dismissedFor != id
        card.isVisible = show

        // 오른쪽 아래 메뉴 버튼 (카드가 떠 있으면 카드의 [옵션]과 겹치므로 아이콘만)
        if (active) {
            val total = dm.totalInSession()
            val n = dm.finishedCount()
            fab.text = if (total > 1) "받는 중 $n/$total · $pct%" else "받는 중 $pct%"
            fab.extend()
        } else {
            fab.text = "저장 메뉴"
            if (id != null && !show) fab.extend() else fab.shrink()
        }
        if (!show || id == null) return

        cardTitle.text = videoTitle ?: "영상 정보 불러오는 중…"
        cardProgress.isVisible = false
        val goLibrary = { startActivity(Intent(this, LibraryActivity::class.java)) }
        val mine = dm.progressOf(id)
        when {
            mine != null -> {
                cardHeadline.text = "저장하는 중… ${mine.percent.toInt()}%"
                cardProgress.isVisible = true
                cardProgress.progress = (mine.percent * 10).toInt()
                btnSave.text = "진행 상황 보기"
                saveAction = goLibrary
            }
            dm.isQueued(id) -> {
                cardHeadline.text = "저장 대기 중이에요"
                btnSave.text = "진행 상황 보기"
                saveAction = goLibrary
            }
            Library.containsAny(id) -> {
                cardHeadline.text = "✓ 이미 저장한 영상이에요"
                btnSave.text = "저장한 영상 보기"
                saveAction = goLibrary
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
        if (Build.VERSION.SDK_INT < 29 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            afterStoragePermission = then
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        then()
    }

    private fun saveCurrent() {
        val id = videoId ?: return
        val title = videoTitle ?: ""
        withPermissions {
            val added = DownloadManager.enqueue(this, listOf(FeedItem(id, title)), prefs.quality, false)
            toast(
                if (added > 0) "저장을 시작했어요. 알림창에서 진행 상황을 볼 수 있어요"
                else "이미 저장했거나 받는 중인 영상이에요"
            )
            refreshUi()
        }
    }

    private fun showOptions() {
        val d = BottomSheetDialog(this)
        val v = layoutInflater.inflate(R.layout.sheet_options, null)
        d.setContentView(v)
        d.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        d.behavior.skipCollapsed = true

        val cookie = CookieManager.getInstance().getCookie("https://www.youtube.com")
        val logged = YouTubeFeed.isLoggedIn(cookie)
        v.findViewById<TextView>(R.id.loginStatus).text =
            if (logged) "✅ 유튜브 로그인됨 — 내 추천 영상을 받을 수 있어요"
            else "로그인하면 내 계정의 추천 영상을 받을 수 있어요"
        v.findViewById<MaterialButton>(R.id.btnLogin).apply {
            text = if (logged) "계정 전환" else "로그인"
            setOnClickListener { d.dismiss(); web.loadUrl(LOGIN_URL) }
        }

        val qualityIds = mapOf(
            R.id.q1080 to "1080", R.id.q720 to "720", R.id.q480 to "480", R.id.q360 to "360", R.id.qAudio to "audio",
        )
        val countIds = mapOf(R.id.c10 to 10, R.id.c30 to 30, R.id.c50 to 50, R.id.c100 to 100, R.id.c200 to 200)
        val qGroup = v.findViewById<ChipGroup>(R.id.qualityGroup)
        val cGroup = v.findViewById<ChipGroup>(R.id.countGroup)
        qGroup.check(qualityIds.entries.firstOrNull { it.value == prefs.quality }?.key ?: R.id.q720)
        cGroup.check(countIds.entries.firstOrNull { it.value == prefs.batchCount }?.key ?: R.id.c100)

        val btnThis = v.findViewById<MaterialButton>(R.id.btnSaveThis)
        val btnHome = v.findViewById<MaterialButton>(R.id.btnHome)
        val btnRelated = v.findViewById<MaterialButton>(R.id.btnRelated)
        fun labels() {
            val q = Prefs.qualityLabel(prefs.quality)
            val c = prefs.batchCount
            btnThis.text = "이 영상 저장 ($q)"
            btnHome.text = "내 추천 영상 ${c}개 저장"
            btnRelated.text = "이 영상과 비슷한 영상 ${c}개 저장"
        }
        labels()
        qGroup.setOnCheckedStateChangeListener { _, ids ->
            ids.firstOrNull()?.let { qualityIds[it] }?.let { prefs.quality = it; labels(); refreshUi() }
        }
        cGroup.setOnCheckedStateChangeListener { _, ids ->
            ids.firstOrNull()?.let { countIds[it] }?.let { prefs.batchCount = it; labels() }
        }
        v.findViewById<MaterialCheckBox>(R.id.skipLong).apply {
            isChecked = prefs.skipLong
            setOnCheckedChangeListener { _, b -> prefs.skipLong = b }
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
                if (DownloadManager.isActive()) DownloadManager.startService(this)
            }
        }
        val batteryStatus = v.findViewById<TextView>(R.id.batteryStatus)
        val btnBattery = v.findViewById<MaterialButton>(R.id.btnBattery)
        val batteryOk = batteryExempt()
        batteryStatus.text = if (batteryOk) "✅ 화면 꺼도 계속 받기: 허용됨"
        else "⚠️ 화면을 끄면 멈출 수 있어요 (배터리 최적화 켜짐)"
        btnBattery.isVisible = !batteryOk
        btnBattery.setOnClickListener { d.dismiss(); requestBatteryExempt() }

        val hasVideo = videoId != null
        v.findViewById<View>(R.id.sectionThis).isVisible = hasVideo
        btnRelated.isVisible = hasVideo
        v.findViewById<TextView>(R.id.thisTitle).text = videoTitle ?: ""
        btnThis.setOnClickListener { d.dismiss(); saveCurrent() }
        btnHome.setOnClickListener { d.dismiss(); startFeed(home = true) }
        btnRelated.setOnClickListener { d.dismiss(); startFeed(home = false) }
        v.findViewById<MaterialButton>(R.id.btnLibrary).setOnClickListener {
            d.dismiss(); startActivity(Intent(this, LibraryActivity::class.java))
        }
        val engineStatus = v.findViewById<TextView>(R.id.engineStatus)
        engineStatus.text = Engine.message
        v.findViewById<MaterialButton>(R.id.btnUpdate).setOnClickListener { btn ->
            btn.isEnabled = false
            engineStatus.text = "최신 버전 확인 중…"
            lifecycleScope.launch {
                val r = withContext(Dispatchers.IO) {
                    try {
                        Engine.forceUpdate(this@MainActivity)
                    } catch (e: Exception) {
                        "업데이트 실패: ${e.message}"
                    }
                }
                engineStatus.text = r
                btn.isEnabled = true
            }
        }
        d.show()
    }

    private fun startFeed(home: Boolean) {
        val cookie = CookieManager.getInstance().getCookie("https://www.youtube.com")
        if (home && !YouTubeFeed.isLoggedIn(cookie)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("로그인이 필요해요")
                .setMessage("내 계정의 추천 영상을 받으려면 이 앱 안의 유튜브에 로그인해야 해요.\n\n로그인한 다음 다시 [저장 메뉴 → 내 추천 영상 저장]을 눌러주세요.")
                .setPositiveButton("로그인하기") { _, _ -> web.loadUrl(LOGIN_URL) }
                .setNegativeButton("취소", null)
                .show()
            return
        }
        val srcId = videoId
        if (!home && srcId == null) return
        val count = prefs.batchCount
        val q = prefs.quality
        val skip = prefs.skipLong
        val skipWatched = prefs.skipWatched

        val estGb = count * (if (skip) 12.0 else 16.0) * Prefs.mbPerMinute(q) / 1024.0
        val freeGb = try {
            StatFs((getExternalFilesDir(null) ?: filesDir).path).availableBytes / 1073741824.0
        } catch (e: Exception) {
            -1.0
        }
        val cm = getSystemService(ConnectivityManager::class.java)
        val metered = cm?.isActiveNetworkMetered == true
        val msg = buildString {
            append(if (home) "내 계정의 추천 영상" else "이 영상과 비슷한 영상")
            append(" ${count}개를 ${Prefs.qualityLabel(q)}로 저장할게요.\n\n")
            append("• 예상 용량: 약 ${"%.1f".format(estGb)}GB (영상 길이에 따라 달라요)\n")
            if (freeGb >= 0) append("• 휴대폰 남은 공간: ${"%.1f".format(freeGb)}GB\n")
            append(if (skipWatched) "• 이미 본 영상과 저장한 영상은 빼고 새 영상으로 채워요\n"
                   else "• 이미 저장한 영상은 빼고 새 영상으로 채워요\n")
            append("• ${prefs.parallel}개씩 동시에 받아요\n")
            if (skip) append("• 1시간 넘는 영상과 라이브는 건너뛰어요\n")
            append(if (batteryExempt()) "• 화면을 꺼도 알림창에서 계속 받아요\n"
                   else "• 화면을 꺼도 계속 받으려면 다음에 뜨는 [배터리 최적화 제외]를 허용해 주세요\n")
            if (metered) append("\n⚠️ 지금 모바일 데이터를 쓰고 있어요. 와이파이에서 받는 걸 추천해요.\n")
            if (freeGb in 0.0..estGb) append("\n⚠️ 남은 공간이 부족할 수 있어요. 개수를 줄이거나 화질을 낮춰보세요.\n")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(if (home) "추천 영상 ${count}개 저장" else "비슷한 영상 ${count}개 저장")
            .setMessage(msg)
            .setPositiveButton("시작") { _, _ ->
                withPermissions { fetchAndEnqueue(home, srcId, cookie, count, q, skip, skipWatched) }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun fetchAndEnqueue(
        home: Boolean, srcId: String?, cookie: String?, count: Int, q: String, skip: Boolean, skipWatched: Boolean,
    ) {
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle(if (home) "추천 영상 목록 불러오는 중" else "비슷한 영상 목록 불러오는 중")
            .setMessage("0 / ${count}개 찾음")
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
                            dlg.setMessage(if (n == YouTubeFeed.CHECKING_HISTORY) "내 시청 기록 확인 중… (본 영상 빼기)" else "$n / ${count}개 찾음")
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
                val added = DownloadManager.enqueue(this@MainActivity, list, q, skip)
                val extra = buildString {
                    if (watchedOut > 0) append("\n이미 본 영상 ${watchedOut}개는 뺐어요")
                    if (list.size < count) append("\n(찾은 영상이 ${list.size}개뿐이에요)")
                }
                toast("${added}개 저장을 시작했어요 · ${prefs.parallel}개씩 동시에$extra")
                refreshUi()
                askBatteryOnce()
            } catch (e: CancellationException) {
                dlg.dismiss()
            } catch (e: Exception) {
                dlg.dismiss()
                alert("목록을 가져오지 못했어요", e.message ?: e.toString())
            }
        }
    }

    // ---------------- 도우미 ----------------

    /** 배터리 최적화에서 빠져 있으면 화면을 꺼도/다른 앱을 써도 다운로드가 안 끊긴다 */
    private fun batteryExempt(): Boolean =
        getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true

    @SuppressLint("BatteryLife")
    private fun requestBatteryExempt() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                toast("[배터리] → [제한 없음]을 골라주세요")
            } catch (_: Exception) {
            }
        }
    }

    private fun askBatteryOnce() {
        if (batteryExempt() || prefs.askedBattery) return
        prefs.askedBattery = true
        MaterialAlertDialogBuilder(this)
            .setTitle("화면 꺼도 계속 받기")
            .setMessage(
                "휴대폰 화면을 끄거나 다른 앱을 써도 끊기지 않게 받으려면, 이 앱을 배터리 최적화에서 빼야 해요.\n\n" +
                    "다음 화면에서 [허용]을 눌러주세요.\n" +
                    "(받을 영상이 없을 때는 배터리를 쓰지 않아요. 나중에 [저장 메뉴]에서도 할 수 있어요)"
            )
            .setPositiveButton("허용하러 가기") { _, _ -> requestBatteryExempt() }
            .setNegativeButton("나중에", null)
            .show()
    }

    private fun alert(title: String, msg: String) {
        MaterialAlertDialogBuilder(this).setTitle(title).setMessage(msg).setPositiveButton("확인", null).show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val HOME_URL = "https://m.youtube.com/"
        const val LOGIN_URL =
            "https://accounts.google.com/ServiceLogin?service=youtube&hl=ko&continue=https%3A%2F%2Fm.youtube.com%2F"
    }
}

object YtUrl {
    private val patterns = listOf(
        Regex("[?&]v=([A-Za-z0-9_-]{11})"),
        Regex("/shorts/([A-Za-z0-9_-]{11})"),
        Regex("youtu\\.be/([A-Za-z0-9_-]{11})"),
        Regex("/live/([A-Za-z0-9_-]{11})"),
    )

    fun isYouTube(url: String?) = url != null && (url.contains("youtube.com") || url.contains("youtu.be"))

    fun videoId(url: String?): String? {
        if (!isYouTube(url)) return null
        for (p in patterns) p.find(url!!)?.let { return it.groupValues[1] }
        return null
    }
}
