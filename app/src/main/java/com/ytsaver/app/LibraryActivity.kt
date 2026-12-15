package com.ytsaver.app

import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 저장한 영상 목록 + 이어보기 + 다운로드 현황 */
class LibraryActivity : AppCompatActivity() {
    private enum class Filter(val label: String) {
        ALL("전체"), NEW("안 본 영상"), PART("보던 영상"), DONE("다 본 영상"), FAV("즐겨찾기"), AUDIO("소리만")
    }

    private lateinit var prefs: Prefs
    private lateinit var root: View
    private lateinit var list: RecyclerView
    private lateinit var searchBar: View
    private lateinit var searchText: EditText
    private lateinit var selectBar: MaterialToolbar
    private lateinit var filters: ChipGroup
    private val chips = HashMap<Filter, Chip>()

    private lateinit var statusCard: MaterialCardView
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var statusProgress: ProgressBar
    private lateinit var btnFailed: MaterialButton
    private lateinit var btnCancel: MaterialButton
    private lateinit var btnMobile: MaterialButton
    private lateinit var tipBox: View
    private lateinit var btnGo: MaterialButton
    private lateinit var continueBox: View
    private lateinit var infoRow: View
    private lateinit var infoText: TextView
    private lateinit var btnDeleteWatched: MaterialButton
    private lateinit var emptyText: TextView
    private lateinit var btnImport: MaterialButton

    private val videos = VideoAdapter(
        onClick = { if (selecting) toggle(it) else play(it) },
        onLongClick = { toggle(it) },
        onMore = { anchor, v -> if (selecting) toggle(v) else showMenu(anchor, v) },
    )
    private val continues = VideoAdapter(cards = true, onClick = { play(it) }, onLongClick = { showContinueMenu(it) })

    private var filter = Filter.ALL
    private var query = ""
    /** 지금 화면에 보이는 순서 그대로 */
    private var shown: List<SavedVideo> = emptyList()
    private val selected = LinkedHashSet<String>()
    /** 고르는 중인지 ([여러 개 고르기]를 누르면 아직 하나도 안 골랐어도 true) */
    private var selecting = false
        get() = field || selected.isNotEmpty()

    private var wasActive = false
    private val dmListener: () -> Unit = {
        refreshStatus()
        // 받기 시작하거나 끝나면 빈 화면의 안내도 바뀌어야 한다
        if (wasActive != DownloadManager.isActive()) refreshList()
    }
    private val listListener: () -> Unit = { refreshList() }
    private var prefListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (selecting) clearSelection() else closeSearch()
        }
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) runImport(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_library)
        prefs = Prefs.get(this)
        root = findViewById(R.id.root)
        list = findViewById(R.id.list)
        searchBar = findViewById(R.id.searchBar)
        searchText = findViewById(R.id.searchText)
        selectBar = findViewById(R.id.selectBar)
        filters = findViewById(R.id.filters)
        edgeToEdge(root, list)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        toolbar.setNavigationOnClickListener { leave() }
        toolbar.inflateMenu(R.menu.library)
        toolbar.setOnMenuItemClickListener {
            when (it.itemId) {
                R.id.mSearch -> openSearch()
                R.id.mSort -> chooseSort()
                R.id.mHistory -> startActivity(Intent(this, HistoryActivity::class.java))
                R.id.mSelect -> startSelecting()
                R.id.mSettings -> showSettings()
                R.id.mGuide -> startActivity(Intent(this, GuideActivity::class.java))
            }
            true
        }
        setupSelectBar()
        setupHeader()

        findViewById<View>(R.id.searchClose).setOnClickListener { closeSearch() }
        searchText.doAfterTextChanged { query = it?.toString().orEmpty().trim(); refreshList() }

        for (f in Filter.entries) {
            val chip = layoutInflater.inflate(R.layout.chip_filter, filters, false) as Chip
            chip.id = View.generateViewId()
            chip.setOnClickListener { setFilter(f) }
            chips[f] = chip
            filters.addView(chip)
        }
        filters.check(chips.getValue(filter).id)

        onBackPressedDispatcher.addCallback(this, back)

        // 밖에서 지운 파일은 목록에서도 빼기
        if (savedInstanceState == null) lifecycleScope.launch {
            val n = withContext(Dispatchers.IO) { Housekeeping.dropMissing(applicationContext) }
            if (n > 0) Snackbar.make(root, "휴대폰에서 지워진 영상 ${n}개를 목록에서 뺐어요", Snackbar.LENGTH_LONG).show()
        }
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_IMPORT, false)) askImport()
    }

    override fun onStart() {
        super.onStart()
        DownloadManager.listeners.add(dmListener)
        Library.listeners.add(listListener)
        History.listeners.add(listListener)
        prefListener = prefs.listen { refreshList() }
        refreshStatus()
        refreshList()
        Housekeeping.lastAutoDelete?.let { (n, size) ->
            Housekeeping.lastAutoDelete = null
            Snackbar.make(root, "다 본 영상 ${n}개를 자동으로 지웠어요 (${Fmt.size(this, size)})", Snackbar.LENGTH_LONG).show()
        }
    }

    override fun onStop() {
        DownloadManager.listeners.remove(dmListener)
        Library.listeners.remove(listListener)
        History.listeners.remove(listListener)
        prefListener?.let { prefs.unlisten(it) }
        super.onStop()
    }

    /** 바로가기로 들어왔으면 뒤로 갈 화면이 없으니 유튜브 화면을 연다 */
    private fun leave() {
        if (isTaskRoot) startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    private fun goYouTube() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    // ---------------- 목록 맨 위 ----------------

    private fun setupHeader() {
        list.layoutManager = LinearLayoutManager(this)   // 머리글을 만들기 전에 있어야 한다
        val h = layoutInflater.inflate(R.layout.header_library, list, false)
        statusCard = h.findViewById(R.id.statusCard)
        statusTitle = h.findViewById(R.id.statusTitle)
        statusDetail = h.findViewById(R.id.statusDetail)
        statusProgress = h.findViewById(R.id.statusProgress)
        btnFailed = h.findViewById(R.id.btnFailed)
        btnCancel = h.findViewById(R.id.btnCancel)
        btnMobile = h.findViewById(R.id.btnMobile)
        tipBox = h.findViewById(R.id.tipBox)
        btnGo = h.findViewById(R.id.btnGo)
        continueBox = h.findViewById(R.id.continueBox)
        infoRow = h.findViewById(R.id.infoRow)
        infoText = h.findViewById(R.id.infoText)
        btnDeleteWatched = h.findViewById(R.id.btnDeleteWatched)
        emptyText = h.findViewById(R.id.emptyText)
        btnImport = h.findViewById(R.id.btnImport)

        h.findViewById<RecyclerView>(R.id.continueList).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            adapter = continues
        }
        list.adapter = ConcatAdapter(SingleViewAdapter(h), videos)

        tipBox.findViewById<TextView>(R.id.tipText).text =
            Words.keep("영상을 누르면 바로 볼 수 있어요. 인터넷이 없어도 돼요.\n길게 누르면 여러 개를 골라 한 번에 지울 수 있어요.")
        tipBox.findViewById<View>(R.id.tipOk).setOnClickListener { prefs.libraryTipClosed = true }
        btnGo.setOnClickListener { goYouTube() }
        h.findViewById<View>(R.id.btnHistory).setOnClickListener { startActivity(Intent(this, HistoryActivity::class.java)) }
        btnMobile.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("모바일 데이터로 받을까요?")
                .say("요금제에 따라 요금이 나올 수 있어요. 지금 남은 영상만 모바일 데이터로 받아요.")
                .setPositiveButton("지금 받기") { _, _ -> DownloadManager.useMobileNow(this) }
                .setNegativeButton("와이파이 기다리기", null)
                .show()
        }
        btnImport.setOnClickListener { askImport() }
        btnDeleteWatched.setOnClickListener { deleteWatched() }
        btnCancel.setOnClickListener {
            if (!DownloadManager.isActive()) {
                DownloadManager.clearFinished()
                return@setOnClickListener
            }
            MaterialAlertDialogBuilder(this)
                .say("받는 중인 영상과 대기 중인 영상을 모두 취소할까요?\n(이미 저장된 영상은 그대로 남아요)")
                .setPositiveButton("모두 취소") { _, _ -> DownloadManager.cancelAll() }
                .setNegativeButton("아니요", null)
                .show()
        }
        btnFailed.setOnClickListener {
            val failed = DownloadManager.failed.toList()
            if (failed.isEmpty()) return@setOnClickListener
            MaterialAlertDialogBuilder(this)
                .setTitle("못 받은 영상 ${failed.size}개")
                .say(failed.take(30).joinToString("\n\n") { (t, e) -> "• ${t.title.ifBlank { t.videoId }}\n   → $e" })
                .setPositiveButton("다시 시도") { _, _ -> DownloadManager.retryFailed(this) }
                .setNegativeButton("닫기", null)
                .show()
        }
    }

    private fun refreshStatus() {
        val dm = DownloadManager
        val active = dm.isActive()
        val waiting = if (active) dm.waiting else null
        val failedN = dm.failed.size
        val finished = dm.doneCount + dm.skipCount + failedN
        val broken = !active && finished == 0 && Engine.state == Engine.State.FAILED
        statusCard.isVisible = active || finished > 0 || broken
        btnCancel.isVisible = !broken
        btnCancel.text = if (active) "모두 취소" else "닫기"
        btnFailed.isVisible = failedN > 0
        btnFailed.text = "못 받은 영상 ${failedN}개 보기"
        btnMobile.isVisible = waiting == Net.WAIT_WIFI
        statusProgress.isVisible = active && waiting == null
        when {
            broken -> {
                statusTitle.text = "준비하지 못했어요"
                statusDetail.text = "앱을 껐다가 다시 켜 주세요. 그래도 안 되면 휴대폰 저장 공간을 확인해 주세요.\n${Engine.message}"
            }
            waiting != null -> {
                statusTitle.text = waiting
                statusDetail.text = "연결되면 남은 영상 ${dm.totalInSession() - finished}개를 알아서 이어 받아요."
            }
            active -> {
                val total = dm.totalInSession()
                val run = dm.runningList()
                statusTitle.text = if (total > 1) "받는 중 · ${total}개 중 ${finished}개 끝" else "받는 중"
                statusDetail.text = when {
                    run.isEmpty() -> if (dm.paused) dm.lastMessage.ifEmpty { "잠시 멈췄어요" } else Engine.message
                    run.size == 1 -> "${run[0].task.title.ifBlank { run[0].task.videoId }}\n${run[0].stage}"
                    else -> run.joinToString("\n") { "${it.percent.toInt().toString().padStart(3)}%  ${it.task.title.ifBlank { it.task.videoId }.take(28)}" }
                }
                statusProgress.progress = (dm.overallPercent() * 10).toInt()
            }
            else -> {
                statusTitle.text = when {
                    dm.cancelled -> "취소했어요"
                    dm.doneCount > 0 -> if (failedN > 0) "다운로드가 끝났어요" else "다 받았어요!"
                    else -> "다운로드 끝"
                }
                statusDetail.text = buildString {
                    append("저장 ${dm.doneCount}개")
                    if (dm.skipCount > 0) append(" · 건너뜀 ${dm.skipCount}개")
                    if (failedN > 0) append(" · 못 받음 ${failedN}개")
                }
            }
        }
    }

    // ---------------- 목록 ----------------

    private fun fits(f: Filter, v: SavedVideo, r: WatchRecord?): Boolean = when (f) {
        Filter.ALL -> true
        Filter.NEW -> !v.isAudio && (r == null || !r.done && !r.partial)
        Filter.PART -> r?.partial == true
        Filter.DONE -> !v.isAudio && r?.done == true && !r.partial
        Filter.FAV -> v.favorite
        Filter.AUDIO -> v.isAudio
    }

    private fun matches(v: SavedVideo): Boolean {
        if (query.isEmpty()) return true
        val text = (v.title + " " + v.channel).lowercase()
        return query.lowercase().split(' ').all { it in text || it in text.replace(" ", "") }
    }

    private fun refreshList() {
        val all = Library.all()
        val hist = History.snapshot()
        wasActive = DownloadManager.isActive()

        for (f in Filter.entries) {
            val n = if (f == Filter.ALL) all.size else all.count { fits(f, it, hist[it.key]) }
            val chip = chips.getValue(f)
            chip.text = "${f.label} $n"
            chip.isVisible = f == Filter.ALL || n > 0
            if (n == 0 && filter == f && f != Filter.ALL) filter = Filter.ALL
        }
        chips.getValue(filter).let { if (!it.isChecked) filters.check(it.id) }
        // 영상이 몇 개 없을 때는 나눠 볼 필요가 없으니 화면을 단순하게
        filters.isVisible = all.size >= 4 || filter != Filter.ALL
        tipBox.isVisible = all.isNotEmpty() && !prefs.libraryTipClosed && !selecting && query.isEmpty()

        shown = sorted(all.filter { fits(filter, it, hist[it.key]) && matches(it) }, hist)
        selected.retainAll(shown.mapTo(HashSet()) { it.key })
        val playing = PlaybackService.currentKey
        videos.submitList(shown.map { v ->
            val r = hist[v.key]
            Row.Item(
                v, "${Prefs.qualityLabel(v.quality)} · ${Fmt.size(this, v.sizeBytes)} · ${state(v, r)}",
                r?.fraction ?: 0f, v.key in selected, if (v.key == playing) VideoAdapter.PLAYING else null, v.channel,
            )
        })

        val partial = if (filter == Filter.ALL && query.isEmpty() && !selecting)
            all.filter { hist[it.key]?.partial == true }.sortedByDescending { hist[it.key]?.lastAt }.take(12) else emptyList()
        continueBox.isVisible = partial.isNotEmpty()
        continues.submitList(partial.map { v ->
            val r = hist.getValue(v.key)
            Row.Item(v, if (r.durationMs > 0) "${Fmt.left(r.durationMs - r.positionMs)} 남음" else "", r.fraction)
        })

        infoRow.isVisible = all.isNotEmpty()
        val free = MediaSaver.freeBytes(this)
        infoText.text = buildString {
            append("영상 ${shown.size}개 · ${Fmt.size(this@LibraryActivity, shown.sumOf { it.sizeBytes })}")
            if (free >= 0) append(" · 남은 공간 ${Fmt.size(this@LibraryActivity, free)}")
        }
        btnDeleteWatched.isVisible = !selecting && query.isEmpty() &&
            (filter == Filter.ALL || filter == Filter.DONE) && all.any { fits(Filter.DONE, it, hist[it.key]) }

        emptyText.isVisible = shown.isEmpty()
        emptyText.text = when {
            all.isNotEmpty() -> "'$query'에 맞는 영상이 없어요."
            DownloadManager.isActive() -> "지금 받고 있어요.\n다 받은 영상부터 여기에 나와요."
            else -> "아직 저장한 영상이 없어요.\n유튜브에서 영상을 열고 [저장]을 누르거나\n추천 영상을 한 번에 받아 보세요."
        }
        btnGo.isVisible = all.isEmpty() && !DownloadManager.isActive()
        btnImport.isVisible = btnGo.isVisible && Importer.places(this).isNotEmpty()
        refreshBars()
    }

    private fun state(v: SavedVideo, r: WatchRecord?): String = when {
        r?.partial == true -> "${Fmt.clock(r.positionMs)}까지 봄"
        r?.done == true -> if (v.isAudio) "들음" else "다 봄"
        else -> "${Fmt.ago(v.savedAt)} 저장"
    }

    private fun sorted(l: List<SavedVideo>, hist: Map<String, WatchRecord>): List<SavedVideo> = when (prefs.sort) {
        "old" -> l.sortedBy { it.savedAt }
        "watched" -> l.sortedByDescending { hist[it.key]?.lastAt ?: 0L }
        "title" -> l.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title })
        "size" -> l.sortedByDescending { it.sizeBytes }
        "short" -> l.sortedBy { if (it.durationMs > 0) it.durationMs else Long.MAX_VALUE }
        else -> l
    }

    private fun setFilter(f: Filter) {
        filter = f
        filters.check(chips.getValue(f).id)
        clearSelection()
        list.scrollToPosition(0)
    }

    private fun chooseSort() {
        val keys = arrayOf("recent", "old", "watched", "title", "size", "short")
        val names = arrayOf("최근에 저장한 순", "오래전에 저장한 순", "최근에 본 순", "제목 순", "용량 큰 순", "짧은 영상부터")
        MaterialAlertDialogBuilder(this)
            .setTitle("순서 바꾸기")
            .setSingleChoiceItems(names, keys.indexOf(prefs.sort)) { d, i ->
                prefs.sort = keys[i]
                list.scrollToPosition(0)
                d.dismiss()
            }
            .show()
    }

    // ---------------- 찾기 ----------------

    private fun openSearch() {
        clearSelection()
        searchBar.isVisible = true
        searchText.requestFocus()
        getSystemService(InputMethodManager::class.java)?.showSoftInput(searchText, 0)
        refreshBars()
    }

    private fun closeSearch() {
        searchBar.isVisible = false
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(searchText.windowToken, 0)
        searchText.setText("")
        refreshBars()
    }

    // ---------------- 여러 개 고르기 ----------------

    private fun setupSelectBar() {
        selectBar.inflateMenu(R.menu.select)
        selectBar.setNavigationOnClickListener { clearSelection() }
        selectBar.setOnMenuItemClickListener {
            val picked = shown.filter { v -> v.key in selected }
            if (picked.isEmpty() && it.itemId != R.id.sAll) {
                Snackbar.make(root, "먼저 영상을 골라 주세요", Snackbar.LENGTH_SHORT).show()
                return@setOnMenuItemClickListener true
            }
            when (it.itemId) {
                R.id.sAll -> {
                    if (selected.size == shown.size) selected.clear() else shown.forEach { v -> selected.add(v.key) }
                    refreshList()
                }
                R.id.sDelete -> VideoActions.confirmDelete(this, picked) { clearSelection() }
                R.id.sFavorite -> {
                    val on = picked.any { v -> !v.favorite }
                    picked.forEach { v -> Library.update(v.key) { o -> o.copy(favorite = on) } }
                    clearSelection()
                }
                R.id.sDone -> { History.setDone(picked, true); clearSelection() }
                R.id.sNew -> { History.setDone(picked, false); clearSelection() }
            }
            true
        }
    }

    /** 메뉴의 [여러 개 고르기]: 길게 누르는 방법을 모르는 사람도 고를 수 있게 */
    private fun startSelecting() {
        if (shown.isEmpty()) return
        closeSearch()
        selecting = true
        refreshList()
        Snackbar.make(root, "고를 영상을 하나씩 눌러 주세요", Snackbar.LENGTH_LONG).show()
    }

    private fun toggle(v: SavedVideo) {
        if (!selected.remove(v.key)) selected.add(v.key)
        refreshList()
    }

    private fun clearSelection() {
        selecting = false
        selected.clear()
        refreshList()
    }

    private fun refreshBars() {
        selectBar.isVisible = selecting
        if (selecting) {
            val size = shown.filter { it.key in selected }.sumOf { it.sizeBytes }
            selectBar.title = if (selected.isEmpty()) "영상을 골라 주세요" else "${selected.size}개 골랐어요"
            selectBar.subtitle = if (selected.isEmpty()) null else Fmt.size(this, size)
        }
        back.isEnabled = selecting || searchBar.isVisible
    }

    // ---------------- 영상 하나 ----------------

    private fun play(v: SavedVideo) {
        val hist = History.snapshot()
        // 다음 영상으로는 같은 종류(영상/소리)만, 이미 다 본 영상은 빼고
        val again = filter == Filter.DONE || filter == Filter.FAV
        PlayerActivity.start(this, v, shown.filter {
            it.key == v.key || it.isAudio == v.isAudio && (again || it.isAudio || !fits(Filter.DONE, it, hist[it.key]))
        })
    }

    private fun showMenu(anchor: View, v: SavedVideo) {
        val r = History.get(v.key)
        val pm = PopupMenu(this, anchor)
        pm.menu.add(0, 1, 0, if (r?.partial == true) "이어서 보기" else "재생")
        if (r?.partial == true) pm.menu.add(0, 2, 1, "처음부터 보기")
        pm.menu.add(0, 3, 2, if (v.favorite) "즐겨찾기에서 빼기" else "즐겨찾기에 넣기")
        if (r?.done != true || r.partial) pm.menu.add(0, 4, 3, "다 본 걸로 표시")
        if (r != null && (r.done || r.partial)) pm.menu.add(0, 5, 4, "안 본 걸로 표시")
        pm.menu.add(0, 6, 5, "여러 개 고르기")
        pm.menu.add(0, 7, 6, "다른 앱으로 열기")
        pm.menu.add(0, 8, 7, "파일 보내기")
        pm.menu.add(0, 9, 8, if (v.isAudio) "음악 앱에 복사" else "갤러리에 복사")
        pm.menu.add(0, 10, 9, "유튜브에서 보기")
        pm.menu.add(0, 11, 10, "삭제")
        pm.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> play(v)
                2 -> { History.rewind(v.key); play(v) }
                3 -> VideoActions.toggleFavorite(v)
                4 -> History.setDone(listOf(v), true)
                5 -> History.setDone(listOf(v), false)
                6 -> toggle(v)
                7 -> VideoActions.openExternal(this, v)
                8 -> VideoActions.shareFile(this, v)
                9 -> VideoActions.copyToGallery(this, v)
                10 -> VideoActions.openInYouTube(this, v.videoId)
                11 -> VideoActions.confirmDelete(this, listOf(v))
            }
            true
        }
        pm.show()
    }

    private fun showContinueMenu(v: SavedVideo) {
        MaterialAlertDialogBuilder(this)
            .setTitle(v.title)
            .setItems(arrayOf("이어서 보기", "처음부터 보기", "다 본 걸로 표시", "이어보기에서 빼기", "삭제")) { _, i ->
                when (i) {
                    0 -> play(v)
                    1 -> { History.rewind(v.key); play(v) }
                    2 -> History.setDone(listOf(v), true)
                    3 -> History.rewind(v.key)
                    4 -> VideoActions.confirmDelete(this, listOf(v))
                }
            }
            .show()
    }

    private fun deleteWatched() {
        val hist = History.snapshot()
        val done = Library.all().filter { fits(Filter.DONE, it, hist[it.key]) }
        val list = done.filter { !it.favorite }
        val kept = done.size - list.size
        if (list.isEmpty()) {
            Snackbar.make(root, "다 본 영상이 모두 즐겨찾기라서 지울 게 없어요", Snackbar.LENGTH_LONG).show()
            return
        }
        VideoActions.confirmDelete(
            this, list, "다 본 영상 ${list.size}개를 삭제할까요?",
            if (kept > 0) "\n즐겨찾기한 ${kept}개는 남겨 둬요." else "",
        )
    }

    // ---------------- 보기 설정 ----------------

    private fun showSettings() {
        val d = BottomSheetDialog(this)
        val v = layoutInflater.inflate(R.layout.sheet_viewer, null)
        d.setContentView(v)
        d.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        d.behavior.skipCollapsed = true
        v.findViewById<MaterialSwitch>(R.id.swAutoNext).apply {
            isChecked = prefs.autoNext
            setOnCheckedChangeListener { _, b -> prefs.autoNext = b }
        }
        v.findViewById<MaterialSwitch>(R.id.swPip).apply {
            isChecked = prefs.autoPip
            setOnCheckedChangeListener { _, b -> prefs.autoPip = b }
        }
        v.findViewById<MaterialSwitch>(R.id.swKeep).apply {
            isChecked = prefs.keepPlaying
            setOnCheckedChangeListener { _, b -> prefs.keepPlaying = b }
        }
        val days = mapOf(R.id.delNever to -1, R.id.delNow to 0, R.id.delDay to 1, R.id.delWeek to 7)
        v.findViewById<ChipGroup>(R.id.autoDelete).apply {
            check(days.entries.firstOrNull { it.value == prefs.autoDeleteDays }?.key ?: R.id.delNever)
            setOnCheckedStateChangeListener { _, ids ->
                ids.firstOrNull()?.let { days[it] }?.let { prefs.autoDeleteDays = it }
            }
        }
        // 이미 다 본 영상이 설정을 바꾸자마자 사라지지 않게, 실제로 지우는 건 앱을 다시 켜거나 다음 영상을 볼 때 한다
        val free = MediaSaver.freeBytes(this)
        v.findViewById<TextView>(R.id.whereText).text =
            "${MediaSaver.WHERE}\n저장한 영상 ${Fmt.size(this, Library.all().sumOf { it.sizeBytes })} · 남은 공간 ${Fmt.size(this, free.coerceAtLeast(0))}\n" +
                Words.keep("갤러리에는 나오지 않아요. 갤러리에서도 보고 싶은 영상은 영상 옆 [⋮] → [갤러리에 복사]를 눌러 주세요.")
        v.findViewById<View>(R.id.btnImport).setOnClickListener { d.dismiss(); askImport() }
        d.show()
    }

    // ---------------- 전에 받은 영상 가져오기 ----------------

    private fun askImport() {
        val place = Importer.places(this).firstOrNull()
        val text = if (place != null)
            "휴대폰의 [$place] 안에서 '유튜브 저장' 폴더를 찾았어요. 앱이 열어 보려면 한 번만 허락해 주세요.\n\n" +
                "1. 다음 화면 맨 아래 [이 폴더 사용] 누르기\n2. [허용] 누르기"
        else
            "휴대폰에서 '유튜브 저장' 폴더를 찾지 못했어요.\n\n다른 곳에 옮겨 두었다면 다음 화면에서 그 폴더를 열고 맨 아래 [이 폴더 사용]을 눌러 주세요."
        MaterialAlertDialogBuilder(this)
            .setTitle("전에 받은 영상 가져오기")
            .say(text)
            .setPositiveButton(if (place != null) "폴더 열기" else "폴더 고르기") { _, _ -> openFolder(place) }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun openFolder(place: String?) {
        try {
            pickFolder.launch(Importer.startAt(place))
        } catch (e: Exception) {
            Toast.makeText(this, "이 휴대폰에는 폴더를 고르는 화면이 없어요", Toast.LENGTH_LONG).show()
        }
    }

    private fun runImport(tree: Uri) {
        var job: Job? = null
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle("영상 가져오는 중")
            .say("폴더를 살펴보고 있어요…")
            .setCancelable(false)
            .setNegativeButton("그만하기") { _, _ -> job?.cancel() }
            .show()
        job = lifecycleScope.launch {
            try {
                val r = withContext(Dispatchers.IO) {
                    Importer.run(applicationContext, tree, stopped = { !isActive }) { i, n, title ->
                        runOnUiThread { dlg.setMessage("$i / $n\n$title") }
                    }
                }
                dlg.dismiss()
                val msg = buildString {
                    if (r.added > 0) append("영상 ${r.added}개를 가져왔어요.")
                    else append("가져올 영상이 없어요.\n이 앱으로 받은 영상이 든 폴더를 골랐는지 확인해 주세요.")
                    if (r.known > 0) append("\n이미 있는 영상 ${r.known}개는 그대로 뒀어요.")
                    if (r.failed > 0) append("\n${r.failed}개는 가져오지 못했어요. 저장 공간을 확인하고 다시 해 주세요.")
                }
                val next = Importer.places(this@LibraryActivity).firstOrNull()
                val b = MaterialAlertDialogBuilder(this@LibraryActivity)
                if (next == null) {
                    b.say(msg).setPositiveButton("확인", null)
                } else {
                    b.say("$msg\n\n[$next] 안에도 '유튜브 저장' 폴더가 있어요. 이어서 가져올까요?")
                        .setPositiveButton("폴더 열기") { _, _ -> openFolder(next) }
                        .setNegativeButton("그만하기", null)
                }
                b.show()
                refreshList()
            } catch (e: CancellationException) {
                dlg.dismiss()
            } catch (e: Exception) {
                dlg.dismiss()
                MaterialAlertDialogBuilder(this@LibraryActivity)
                    .setTitle("가져오지 못했어요").say(e.message ?: e.toString()).setPositiveButton("확인", null).show()
            }
        }
    }

    companion object {
        /** true면 열자마자 전에 받은 영상 가져오기를 시작한다 */
        const val EXTRA_IMPORT = "import"
    }
}

/** 상태바·내비게이션바까지 화면을 넓게 쓰고, 목록이 그 뒤에 가리지 않게 여백을 준다 */
internal fun AppCompatActivity.edgeToEdge(root: View, list: View?) {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    // 밝은 화면에서는 상태바/내비게이션바 아이콘을 어둡게 (안 그러면 흰 바탕에 흰 아이콘이라 안 보임)
    val night = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES
    WindowInsetsControllerCompat(window, window.decorView).apply {
        isAppearanceLightStatusBars = !night
        isAppearanceLightNavigationBars = !night
    }
    ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        val bottom = maxOf(bars.bottom, ime.bottom)
        v.updatePadding(top = bars.top, left = bars.left, right = bars.right, bottom = if (list == null) bottom else 0)
        list?.updatePadding(bottom = bottom + (16 * resources.displayMetrics.density).toInt())
        insets
    }
}
