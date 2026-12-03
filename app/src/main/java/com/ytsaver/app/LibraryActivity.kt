package com.ytsaver.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.ImageLoader
import coil.decode.VideoFrameDecoder
import coil.load
import coil.request.videoFrameMillis
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** 저장한 영상 목록 + 다운로드 현황 */
class LibraryActivity : AppCompatActivity() {
    private lateinit var statusCard: MaterialCardView
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var statusProgress: ProgressBar
    private lateinit var btnFailed: MaterialButton
    private lateinit var btnCancel: MaterialButton
    private lateinit var emptyText: TextView
    private lateinit var adapter: Adapter
    private lateinit var imageLoader: ImageLoader

    private val dmListener: () -> Unit = { refreshStatus() }
    private val libListener: () -> Unit = { refreshList() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_library)
        // 밝은 화면에서는 상태바/내비게이션바 아이콘을 어둡게 (안 그러면 흰 바탕에 흰 아이콘이라 안 보임)
        val night = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(top = bars.top, left = bars.left, right = bars.right)
            findViewById<View>(R.id.list).updatePadding(bottom = bars.bottom + (16 * resources.displayMetrics.density).toInt())
            insets
        }
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }

        statusCard = findViewById(R.id.statusCard)
        statusTitle = findViewById(R.id.statusTitle)
        statusDetail = findViewById(R.id.statusDetail)
        statusProgress = findViewById(R.id.statusProgress)
        btnFailed = findViewById(R.id.btnFailed)
        btnCancel = findViewById(R.id.btnCancel)
        emptyText = findViewById(R.id.emptyText)

        btnCancel.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setMessage("받는 중인 영상과 대기 중인 영상을 모두 취소할까요?\n(이미 저장된 영상은 그대로 남아요)")
                .setPositiveButton("모두 취소") { _, _ -> DownloadManager.cancelAll() }
                .setNegativeButton("아니요", null)
                .show()
        }
        btnFailed.setOnClickListener {
            val list = DownloadManager.failed.toList()
            if (list.isEmpty()) return@setOnClickListener
            val detail = list.take(30).joinToString("\n\n") { (t, e) -> "• ${t.title.ifBlank { t.videoId }}\n   → $e" }
            MaterialAlertDialogBuilder(this)
                .setTitle("실패한 영상 ${list.size}개")
                .setMessage(detail)
                .setPositiveButton("다시 시도") { _, _ ->
                    val n = DownloadManager.retryFailed(this)
                    Toast.makeText(this, "${n}개 다시 받기 시작", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("닫기", null)
                .show()
        }

        imageLoader = ImageLoader.Builder(this)
            .components { add(VideoFrameDecoder.Factory()) }
            .crossfade(true)
            .build()
        adapter = Adapter()
        val rv = findViewById<RecyclerView>(R.id.list)
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter
    }

    override fun onStart() {
        super.onStart()
        DownloadManager.listeners.add(dmListener)
        Library.listeners.add(libListener)
        refreshStatus()
        refreshList()
    }

    override fun onStop() {
        DownloadManager.listeners.remove(dmListener)
        Library.listeners.remove(libListener)
        super.onStop()
    }

    private fun refreshStatus() {
        val dm = DownloadManager
        val active = dm.isActive()
        val failedN = dm.failed.size
        val finished = dm.doneCount + dm.skipCount + failedN
        statusCard.isVisible = active || finished > 0 || Engine.state == Engine.State.FAILED
        btnCancel.isVisible = active
        btnFailed.isVisible = failedN > 0
        btnFailed.text = "실패 ${failedN}개 보기"
        if (active) {
            val total = dm.totalInSession()
            val run = dm.runningList()
            statusTitle.text = "받는 중 · 완료 $finished / $total" + (if (run.size > 1) " · ${run.size}개 동시에" else "")
            statusDetail.text = when {
                run.isEmpty() -> Engine.message
                run.size == 1 -> "${run[0].task.title.ifBlank { run[0].task.videoId }}\n${run[0].stage}"
                else -> run.joinToString("\n") { "${it.percent.toInt().toString().padStart(3)}%  ${it.task.title.ifBlank { it.task.videoId }.take(28)}" }
            }
            statusProgress.isVisible = true
            statusProgress.progress = (dm.overallPercent() * 10).toInt()
        } else {
            statusTitle.text = "다운로드 끝"
            statusDetail.text = buildString {
                append("저장 ${dm.doneCount}개")
                if (dm.skipCount > 0) append(" · 건너뜀 ${dm.skipCount}개")
                if (failedN > 0) append(" · 실패 ${failedN}개")
                if (dm.lastMessage.isNotEmpty()) append("\n${dm.lastMessage}")
            }
            statusProgress.isVisible = false
        }
    }

    private fun refreshList() {
        val items = Library.all()
        adapter.submit(items)
        emptyText.isVisible = items.isEmpty()
    }

    private fun play(v: SavedVideo) {
        startActivity(Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_URI, v.uri))
    }

    private fun showMenu(anchor: View, v: SavedVideo) {
        val pm = PopupMenu(this, anchor)
        pm.menu.add(0, 1, 0, "재생")
        pm.menu.add(0, 2, 1, "다른 앱으로 열기")
        pm.menu.add(0, 3, 2, "유튜브에서 보기")
        pm.menu.add(0, 4, 3, "삭제")
        pm.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> play(v)
                2 -> openExternal(v)
                3 -> startActivity(
                    Intent(this, MainActivity::class.java)
                        .setAction(Intent.ACTION_SEND)
                        .putExtra(Intent.EXTRA_TEXT, "https://www.youtube.com/watch?v=${v.videoId}")
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                )
                4 -> confirmDelete(v)
            }
            true
        }
        pm.show()
    }

    private fun openExternal(v: SavedVideo) {
        val uri = Uri.parse(v.uri)
        if (uri.scheme == "file") {
            Toast.makeText(this, "이 휴대폰에서는 갤러리 앱의 '유튜브 저장' 폴더에서 열어주세요", Toast.LENGTH_LONG).show()
            return
        }
        try {
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_VIEW).setDataAndType(uri, if (v.isAudio) "audio/*" else "video/*")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                    "열 앱 선택",
                )
            )
        } catch (e: Exception) {
            Toast.makeText(this, "열 수 있는 앱이 없어요", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDelete(v: SavedVideo) {
        MaterialAlertDialogBuilder(this)
            .setTitle("삭제할까요?")
            .setMessage("${v.title}\n\n휴대폰에서 파일이 지워져요.")
            .setPositiveButton("삭제") { _, _ ->
                val ok = MediaSaver.delete(this, v)
                Library.remove(v)
                if (!ok) Toast.makeText(this, "목록에서만 지웠어요. 파일은 갤러리에서 직접 지워주세요", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        private var items: List<SavedVideo> = emptyList()

        @Suppress("NotifyDataSetChanged")
        fun submit(list: List<SavedVideo>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_video, parent, false))

        override fun onBindViewHolder(h: Holder, position: Int) {
            val v = items[position]
            h.title.text = v.title
            val size = Formatter.formatShortFileSize(this@LibraryActivity, v.sizeBytes)
            val ago = DateUtils.getRelativeTimeSpanString(v.savedAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            h.sub.text = "${Prefs.qualityLabel(v.quality)} · $size · $ago"
            if (v.isAudio) {
                h.thumb.setImageResource(R.drawable.ic_music)
                h.thumb.scaleType = ImageView.ScaleType.CENTER
            } else {
                h.thumb.scaleType = ImageView.ScaleType.CENTER_CROP
                h.thumb.load(Uri.parse(v.uri), imageLoader) { videoFrameMillis(3000) }
            }
            h.itemView.setOnClickListener { play(v) }
            h.more.setOnClickListener { showMenu(it, v) }
        }
    }

    private class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val thumb: ImageView = view.findViewById(R.id.thumb)
        val title: TextView = view.findViewById(R.id.title)
        val sub: TextView = view.findViewById(R.id.sub)
        val more: ImageButton = view.findViewById(R.id.more)
    }
}
