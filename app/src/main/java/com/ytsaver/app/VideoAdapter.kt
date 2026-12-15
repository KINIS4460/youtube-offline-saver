package com.ytsaver.app

import android.content.Context
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.ImageLoader
import coil.decode.VideoFrameDecoder
import coil.dispose
import coil.load
import coil.request.videoFrameMillis
import com.google.android.material.color.MaterialColors

/** 썸네일 그림: 저장해 둔 유튜브 썸네일 → 없으면 영상 속 한 장면 → 그것도 없으면 아이콘 */
object Covers {
    @Volatile private var loader: ImageLoader? = null

    private fun loader(ctx: Context): ImageLoader = loader ?: synchronized(this) {
        loader ?: ImageLoader.Builder(ctx.applicationContext)
            .components { add(VideoFrameDecoder.Factory()) }
            .crossfade(true)
            .build()
            .also { loader = it }
    }

    fun load(iv: ImageView, v: SavedVideo) {
        val f = Thumbs.file(iv.context, v.videoId)
        when {
            f.length() > 0 -> {
                iv.scaleType = ImageView.ScaleType.CENTER_CROP
                iv.load(f, loader(iv.context))
            }
            v.uri.isNotEmpty() && !v.isAudio -> {
                iv.scaleType = ImageView.ScaleType.CENTER_CROP
                iv.load(Uri.parse(v.uri), loader(iv.context)) { videoFrameMillis(3000) }
            }
            else -> {
                iv.dispose()
                iv.scaleType = ImageView.ScaleType.CENTER
                iv.setImageResource(if (v.isAudio) R.drawable.ic_music else R.drawable.ic_video_thumb)
            }
        }
    }
}

sealed interface Row {
    /** 시청 기록의 "오늘", "어제" */
    data class Day(val text: String) : Row

    data class Item(
        val v: SavedVideo,
        /** 화질, 크기, 어디까지 봤는지 (한 줄) */
        val sub: String,
        /** 빨간 줄 길이 0~1 */
        val watched: Float,
        val selected: Boolean = false,
        /** 썸네일 위에 덮어 쓸 글자 ("재생 중", "지운 영상") */
        val mark: String? = null,
        /** 채널 이름. 비어 있으면 안 나온다 */
        val channel: String = "",
    ) : Row
}

/** 보관함 · 시청 기록 · 플레이어의 다음 영상에서 같이 쓰는 영상 목록 */
class VideoAdapter(
    /** 가로로 넘기는 카드 모양 (이어보기) */
    private val cards: Boolean = false,
    private val onClick: (SavedVideo) -> Unit,
    private val onLongClick: ((SavedVideo) -> Unit)? = null,
    private val onMore: ((View, SavedVideo) -> Unit)? = null,
) : ListAdapter<Row, RecyclerView.ViewHolder>(DIFF) {

    override fun getItemViewType(position: Int) = if (getItem(position) is Row.Day) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == 0) DayHolder(inflater.inflate(R.layout.item_day, parent, false) as TextView)
        else ItemHolder(inflater.inflate(if (cards) R.layout.item_continue else R.layout.item_video, parent, false))
    }

    override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is Row.Day -> (h as DayHolder).text.text = row.text
            is Row.Item -> (h as ItemHolder).bind(row, loadImage = true)
        }
    }

    /** 썸네일은 그대로이고 글자나 진행 줄만 바뀌었을 때는 그림을 다시 안 불러온다 (깜빡임 방지) */
    override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        val row = getItem(position)
        if (payloads.isNotEmpty() && h is ItemHolder && row is Row.Item) h.bind(row, loadImage = false)
        else super.onBindViewHolder(h, position, payloads)
    }

    private class DayHolder(val text: TextView) : RecyclerView.ViewHolder(text)

    private inner class ItemHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val thumb: ImageView = view.findViewById(R.id.thumb)
        private val badge: TextView = view.findViewById(R.id.badge)
        private val star: View = view.findViewById(R.id.star)
        private val watched: ProgressBar = view.findViewById(R.id.watched)
        private val mark: View = view.findViewById(R.id.mark)
        private val markText: TextView = view.findViewById(R.id.markText)
        private val markCheck: View = view.findViewById(R.id.markCheck)
        private val title: TextView = view.findViewById(R.id.title)
        private val channel: TextView? = view.findViewById(R.id.channel)
        private val sub: TextView = view.findViewById(R.id.sub)
        private val more: ImageButton? = view.findViewById(R.id.more)
        private val normalColor = title.currentTextColor

        fun bind(row: Row.Item, loadImage: Boolean) {
            val v = row.v
            if (loadImage) Covers.load(thumb, v)
            title.text = v.title.ifBlank { v.videoId }
            title.setTextColor(
                if (row.mark == PLAYING) MaterialColors.getColor(title, com.google.android.material.R.attr.colorPrimary)
                else normalColor
            )
            channel?.text = row.channel
            channel?.isVisible = row.channel.isNotBlank()
            sub.text = row.sub
            badge.isVisible = v.durationMs > 0 || v.isAudio
            badge.text = when {
                v.isAudio && v.durationMs > 0 -> "♪ " + Fmt.clock(v.durationMs)
                v.isAudio -> "♪ 소리"
                else -> Fmt.clock(v.durationMs)
            }
            star.isVisible = v.favorite
            watched.isVisible = row.watched > 0f
            watched.progress = (row.watched * 1000).toInt()
            mark.isVisible = row.selected || row.mark != null
            markCheck.isVisible = row.selected
            markText.isVisible = !row.selected && row.mark != null
            markText.text = row.mark
            itemView.isActivated = row.selected
            itemView.contentDescription = null
            itemView.setOnClickListener { onClick(v) }
            if (onLongClick != null) itemView.setOnLongClickListener { onLongClick.invoke(v); true }
            more?.isVisible = onMore != null
            more?.setOnClickListener { onMore?.invoke(it, v) }
        }
    }

    companion object {
        const val PLAYING = "재생 중"

        private val DIFF = object : DiffUtil.ItemCallback<Row>() {
            override fun areItemsTheSame(a: Row, b: Row) = when {
                a is Row.Item && b is Row.Item -> a.v.key == b.v.key
                a is Row.Day && b is Row.Day -> a.text == b.text
                else -> false
            }

            override fun areContentsTheSame(a: Row, b: Row) = a == b

            override fun getChangePayload(a: Row, b: Row): Any? =
                if (a is Row.Item && b is Row.Item && a.v.uri == b.v.uri) "text" else null
        }
    }
}

/** 목록 맨 위에 붙는 한 칸짜리 화면 */
class SingleViewAdapter(private val view: View) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    override fun getItemCount() = 1
    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {}
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        (view.parent as? ViewGroup)?.removeView(view)
        view.layoutParams = RecyclerView.LayoutParams(
            RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT,
        )
        return object : RecyclerView.ViewHolder(view) {}
    }
}
