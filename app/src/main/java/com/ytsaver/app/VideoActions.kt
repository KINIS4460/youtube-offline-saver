package com.ytsaver.app

import android.content.ClipData
import android.content.Intent
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 영상 하나(또는 여러 개)로 할 수 있는 일. 보관함 · 시청 기록 · 플레이어에서 같이 쓴다. */
object VideoActions {
    private fun toast(a: AppCompatActivity, s: String, long: Boolean = false) =
        Toast.makeText(a, s, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

    fun openInYouTube(a: AppCompatActivity, videoId: String) {
        a.startActivity(
            Intent(a, MainActivity::class.java)
                .setAction(Intent.ACTION_SEND)
                .putExtra(Intent.EXTRA_TEXT, "https://www.youtube.com/watch?v=$videoId")
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        )
    }

    fun openExternal(a: AppCompatActivity, v: SavedVideo) {
        try {
            val uri = MediaSaver.shareUri(a, v)
            a.startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_VIEW).setDataAndType(uri, if (v.isAudio) "audio/*" else "video/*")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                    "열 앱 선택",
                )
            )
        } catch (e: Exception) {
            toast(a, "열 수 있는 앱이 없어요")
        }
    }

    fun shareFile(a: AppCompatActivity, v: SavedVideo) {
        try {
            val uri = MediaSaver.shareUri(a, v)
            val send = Intent(Intent.ACTION_SEND).setType(if (v.isAudio) "audio/*" else "video/*")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newUri(a.contentResolver, v.title, uri)
            a.startActivity(Intent.createChooser(send, "파일 보내기"))
        } catch (e: Exception) {
            toast(a, "보낼 수 없어요")
        }
    }

    fun copyToGallery(a: AppCompatActivity, v: SavedVideo) {
        toast(a, "갤러리에 복사하는 중…")
        val app = a.applicationContext
        a.lifecycleScope.launch {
            val msg = withContext(Dispatchers.IO) {
                try {
                    MediaSaver.copyToGallery(app, v)
                    if (v.isAudio) "음악 앱에서도 들을 수 있게 복사했어요" else "갤러리의 '유튜브 저장' 앨범에 복사했어요"
                } catch (e: Exception) {
                    "복사하지 못했어요: ${e.message}"
                }
            }
            Toast.makeText(app, msg, Toast.LENGTH_LONG).show()
        }
    }

    fun toggleFavorite(v: SavedVideo) = Library.update(v.key) { it.copy(favorite = !it.favorite) }

    /** 물어보고 지운다. 지운 다음에 after를 부른다. */
    fun confirmDelete(a: AppCompatActivity, list: List<SavedVideo>, title: String? = null, note: String = "", after: () -> Unit = {}) {
        if (list.isEmpty()) return
        val size = Fmt.size(a, list.sumOf { it.sizeBytes })
        val body = buildString {
            if (list.size == 1) append("${list[0].title}\n\n휴대폰에서 파일이 지워져요. ($size)")
            else append("휴대폰에서 파일이 지워지고 $size 공간이 생겨요.")
            append(note)
            append("\n시청 기록은 남아요.")
        }
        MaterialAlertDialogBuilder(a)
            .setTitle(title ?: if (list.size == 1) "이 영상을 삭제할까요?" else "영상 ${list.size}개를 삭제할까요?")
            .say(body)
            .setPositiveButton("삭제") { _, _ -> delete(a, list, after) }
            .setNegativeButton("취소", null)
            .show()
    }

    fun delete(a: AppCompatActivity, list: List<SavedVideo>, after: () -> Unit = {}) {
        val app = a.applicationContext
        after()   // 플레이어에서 재생 중이던 영상이면 먼저 내려놓는다
        App.scope.launch {
            val size = list.sumOf { it.sizeBytes }
            val failed = Housekeeping.delete(app, list)
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    app,
                    if (failed > 0) "목록에서는 지웠지만 파일 ${failed}개는 못 지웠어요. [내 파일] 앱에서 직접 지워 주세요"
                    else if (list.size == 1) "삭제했어요 (${Fmt.size(app, size)})"
                    else "${list.size}개를 삭제했어요 (${Fmt.size(app, size)})",
                    if (failed > 0) Toast.LENGTH_LONG else Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    /** 지운 영상을 다시 받는다 */
    fun downloadAgain(a: AppCompatActivity, videoId: String, title: String, audio: Boolean) {
        val q = if (audio) "audio" else Prefs.get(a).quality.let { if (it == "audio") "720" else it }
        val n = DownloadManager.enqueue(a, listOf(FeedItem(videoId, title)), q, false)
        toast(a, if (n > 0) "다시 받기 시작했어요 (${Prefs.qualityLabel(q)})" else "이미 받는 중이에요")
    }
}
