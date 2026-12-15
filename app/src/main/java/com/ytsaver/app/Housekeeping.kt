package com.ytsaver.app

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log

/** 보관함 정리: 파일 지우기, 다 본 영상 자동 삭제, 예전 버전에서 받은 영상을 앱 전용 폴더로 옮기기 */
object Housekeeping {
    private const val TAG = "Housekeeping"

    /** 자동 삭제로 지운 결과. 다음에 보관함을 열 때 한 번 알려준다. */
    @Volatile var lastAutoDelete: Pair<Int, Long>? = null

    fun onAppStart(ctx: Context) {
        try {
            MediaSaver.cleanLeftovers(ctx)
            Downloader.cleanTmp(ctx)
            moveOldGalleryFiles(ctx)
            autoDelete(ctx)
            Thumbs.prune(ctx)
        } catch (e: Exception) {
            Log.w(TAG, "onAppStart", e)
        }
    }

    /** 파일과 목록에서 지운다. 시청 기록은 남는다. 못 지운 파일 수를 돌려준다. */
    fun delete(ctx: Context, list: Collection<SavedVideo>): Int {
        var failed = 0
        for (v in list) if (!MediaSaver.delete(ctx, v.uri)) failed++
        Library.remove(list.map { it.key })
        return failed
    }

    /** 다 본 영상 중 자동 삭제할 때가 된 것. 즐겨찾기한 영상, 소리만 저장한 것, 지금 재생 중인 영상은 뺀다. */
    @Synchronized
    fun autoDelete(ctx: Context) {
        val days = Prefs.get(ctx).autoDeleteDays
        if (days < 0) return
        val limit = System.currentTimeMillis() - days * 24L * 60 * 60 * 1000
        val playing = PlaybackService.currentKey
        val list = Library.all().filter { v ->
            val r = History.get(v.key)
            r != null && r.done && !r.partial && r.doneAt <= limit && !v.favorite && !v.isAudio && v.key != playing
        }
        if (list.isEmpty()) return
        delete(ctx, list)
        val before = lastAutoDelete
        lastAutoDelete = (before?.first ?: 0) + list.size to (before?.second ?: 0L) + list.sumOf { it.sizeBytes }
        Log.i(TAG, "auto deleted ${list.size}")
    }

    /** 휴대폰에서 파일이 직접 지워진 영상은 목록에서도 뺀다. 뺀 개수를 돌려준다. */
    fun dropMissing(ctx: Context): Int {
        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) return 0
        val gone = Library.all().filter { !MediaSaver.exists(ctx, it.uri) }
        Library.remove(gone.map { it.key })
        return gone.size
    }

    /** 2.0 버전이 갤러리(Movies/유튜브 저장)에 넣어 둔 영상을 앱 전용 폴더로 옮긴다 (2.0 위에 바로 업데이트한 경우) */
    private fun moveOldGalleryFiles(ctx: Context) {
        for (v in Library.all()) {
            val uri = Uri.parse(v.uri)
            val old = uri.authority == "media" || uri.scheme == "file" && uri.path.orEmpty().let {
                it.contains("/Movies/${MediaSaver.FOLDER}/") || it.contains("/Music/${MediaSaver.FOLDER}/")
            }
            if (!old) continue
            try {
                val mime = ctx.contentResolver.getType(uri).orEmpty()
                val ext = when {
                    uri.scheme == "file" -> uri.path.orEmpty().substringAfterLast('.')
                    mime.contains("webm") -> "webm"
                    mime.contains("matroska") -> "mkv"
                    mime.contains("mpeg") && v.isAudio -> "mp3"
                    else -> if (v.isAudio) "m4a" else "mp4"
                }
                val dest = MediaSaver.copyIn(ctx, MediaSaver.fileName(v.title, v.videoId, ext)) { MediaSaver.open(ctx, v) }
                if (v.sizeBytes > 0 && dest.length() != v.sizeBytes) {
                    dest.delete()
                    continue
                }
                Library.update(v.key) { it.copy(uri = Uri.fromFile(dest).toString()) }
                MediaSaver.delete(ctx, v.uri)
            } catch (e: Exception) {
                Log.w(TAG, "move ${v.videoId}", e)   // 다음에 앱을 켤 때 다시 해 본다
            }
        }
    }
}
