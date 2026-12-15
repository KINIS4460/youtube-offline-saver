package com.ytsaver.app

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** 시청 기록: 언제 무엇을 어디까지 봤는지. 영상을 지워도 기록은 남아서 다시 받을 수 있다. */
class HistoryActivity : AppCompatActivity() {
    private lateinit var emptyText: View
    private lateinit var list: RecyclerView
    private val adapter = VideoAdapter(onClick = { open(it) }, onMore = { a, v -> showMenu(a, v) })
    private val listener: () -> Unit = { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)
        emptyText = findViewById(R.id.emptyText)
        list = findViewById(R.id.list)
        edgeToEdge(findViewById(R.id.root), list)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            setNavigationOnClickListener { finish() }
            menu.add("기록 모두 지우기").setOnMenuItemClickListener { confirmClear(); true }
        }
    }

    override fun onStart() {
        super.onStart()
        Library.listeners.add(listener)
        History.listeners.add(listener)
        refresh()
    }

    override fun onStop() {
        Library.listeners.remove(listener)
        History.listeners.remove(listener)
        super.onStop()
    }

    private fun refresh() {
        val records = History.all()
        val rows = ArrayList<Row>()
        var day = ""
        for (r in records) {
            val d = Fmt.day(r.lastAt)
            if (d != day) {
                day = d
                rows.add(Row.Day(d))
            }
            val saved = Library.byKey(r.key)
            val v = saved ?: SavedVideo(r.videoId, r.title, "", r.isAudio, 0, 0, "", r.channel, r.durationMs)
            val state = when {
                r.partial -> "${Fmt.clock(r.positionMs)}까지 봄"
                r.done -> if (r.isAudio) "들음" else "다 봄"
                else -> "조금 봄"
            }
            rows.add(
                Row.Item(
                    v, "${Fmt.time(r.lastAt)} · $state", r.fraction,
                    mark = if (saved == null) "지운 영상" else null, channel = r.channel,
                )
            )
        }
        adapter.submitList(rows)
        emptyText.isVisible = rows.isEmpty()
        list.isVisible = rows.isNotEmpty()
    }

    private fun open(v: SavedVideo) {
        val saved = Library.byKey(v.key)
        if (saved != null) {
            PlayerActivity.start(this, saved)
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("휴대폰에서 지운 영상이에요")
            .say(v.title + "\n\n다시 받으면 보던 곳부터 이어서 볼 수 있어요.")
            .setPositiveButton("다시 받기") { _, _ -> VideoActions.downloadAgain(this, v.videoId, v.title, v.isAudio) }
            .setNeutralButton("유튜브에서 보기") { _, _ -> VideoActions.openInYouTube(this, v.videoId) }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun showMenu(anchor: View, v: SavedVideo) {
        val saved = Library.byKey(v.key)
        val pm = PopupMenu(this, anchor)
        pm.menu.add(0, 1, 0, "기록에서 지우기")
        if (saved != null) pm.menu.add(0, 2, 1, "영상 삭제") else pm.menu.add(0, 3, 1, "다시 받기")
        pm.menu.add(0, 4, 2, "유튜브에서 보기")
        pm.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> History.remove(v.key)
                2 -> saved?.let { s -> VideoActions.confirmDelete(this, listOf(s)) }
                3 -> VideoActions.downloadAgain(this, v.videoId, v.title, v.isAudio)
                4 -> VideoActions.openInYouTube(this, v.videoId)
            }
            true
        }
        pm.show()
    }

    private fun confirmClear() {
        MaterialAlertDialogBuilder(this)
            .setTitle("시청 기록을 모두 지울까요?")
            .say("어디까지 봤는지도 같이 지워져요. 저장한 영상은 그대로 남아요.")
            .setPositiveButton("모두 지우기") { _, _ -> History.clear() }
            .setNegativeButton("취소", null)
            .show()
    }
}
