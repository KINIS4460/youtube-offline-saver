package com.ytsaver.app

import android.content.Context
import android.net.Uri
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File

/** yt-dlp로 영상 1개를 받아서 앱 전용 폴더(Download/유튜브 저장)에 넣는다. */
object Downloader {
    sealed class Result {
        data class Ok(val saved: SavedVideo) : Result()
        data class Skipped(val reason: String) : Result()
        /** retry: 인터넷이 잠깐 안 좋았던 것처럼 다시 해 보면 될 수 있는 실패 */
        data class Failed(val error: String, val retry: Boolean = false) : Result()
        data object Canceled : Result()
    }

    private val MEDIA_EXT = setOf("mp4", "m4a", "webm", "mkv", "mp3", "opus", "mov")

    /**
     * 화질 고르기 (yt-dlp -f).
     *  - 1080p까지: 휴대폰 어디서나 재생되는 H.264(avc1) + AAC(m4a)
     *  - 1440p·4K: 유튜브가 VP9·AV1으로만 주기 때문에 그걸 받고, 그 화질이 없는 영상은 있는 것 중 제일 좋은 H.264
     * [height>1080][width>1080]은 짧은 쪽이 1080보다 크다는 뜻이라 세로 영상(Shorts)도 맞게 고른다.
     */
    fun formatFor(q: String): String {
        if (q == "audio") return "ba[ext=m4a]/ba/b"
        val list = ArrayList<String>()
        if ((q.toIntOrNull() ?: 720) > 1080) {
            list += "bv*[height>1080][width>1080]+ba[ext=m4a]"
            list += "bv*[height>1080][width>1080]+ba"
        }
        list += listOf("bv*[vcodec^=avc1]+ba[ext=m4a]", "bv*[vcodec^=avc]+ba[ext=m4a]", "bv*+ba[ext=m4a]", "bv*+ba", "b")
        return list.joinToString("/")
    }

    /**
     * 고르는 순서 (yt-dlp -S). res:N = 짧은 쪽이 N 이하인 것 중 제일 큰 것.
     * 4K는 HDR이면 일반 화면에서 색이 흐려 보여서 SDR을 먼저, 기기 지원이 넓은 VP9을 AV1보다 먼저 고른다.
     */
    fun sortFor(q: String): String? {
        val h = q.toIntOrNull() ?: return null
        return if (h > 1080) "lang,res:$h,hdr:SDR,vcodec:vp9" else "lang,res:$h,vcodec:h264"
    }

    /** "2160p60+medium" 같은 설명이나 가로세로 크기에서 실제로 받은 화질을 알아낸다 */
    fun realQuality(note: String, size: String, asked: String): String {
        Regex("(\\d{3,4})p").find(note)?.let {
            // 가로로 아주 긴 영상은 유튜브가 높이 360짜리를 480p라고 부른다. 고른 화질보다 높게 보이지 않게
            val got = it.groupValues[1]
            val max = asked.toIntOrNull()
            return if (max != null && got.toInt() > max) asked else got
        }
        val wh = size.split('x').mapNotNull { it.toIntOrNull() }
        if (wh.size == 2 && wh.min() > 0) {
            return labelFor(wh[0], wh[1])
        }
        return asked
    }

    /** 가로세로 크기 → "2160", "1080" 같은 화질 이름. 영화처럼 옆으로 긴 영상은 16:9로 쳐서 센다 (유튜브와 같은 방식) */
    fun labelFor(w: Int, h: Int): String {
        val side = maxOf(minOf(w, h), maxOf(w, h) * 9 / 16)
        return (listOf(4320, 2160, 1440, 1080, 720, 480, 360, 240).firstOrNull { side >= it * 0.95 } ?: 144).toString()
    }

    // ---- 받는 중인 파일을 두는 곳. 와이파이가 끊겼다 돌아오면 받던 데서 이어 받도록 멈춰도 지우지 않는다 ----

    private fun tmpRoot(ctx: Context) = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "tmp")

    fun tmpName(task: Task) = "${task.videoId}_${task.quality}"

    fun clearTmp(ctx: Context, task: Task) {
        File(tmpRoot(ctx), tmpName(task)).deleteRecursively()
    }

    /** 앱을 켤 때: 더 받을 일이 없는 조각 파일 치우기 */
    fun cleanTmp(ctx: Context) {
        val keep = DownloadManager.pendingNames()
        tmpRoot(ctx).listFiles()?.filter { it.name !in keep }?.forEach { it.deleteRecursively() }
    }

    fun download(ctx: Context, task: Task, onProgress: (Float, String) -> Unit): Result {
        val tmp = File(tmpRoot(ctx), tmpName(task))
        tmp.mkdirs()

        // 진행률 계산: 영상(앞 85%) → 소리(뒤 15%) 순서로 받는다
        val formats = ArrayList<String>()
        val parts = if (task.isAudio) 1 else 2
        val pid = task.id.toString()
        onProgress(0f, "영상 정보 확인 중…")

        // 1차: JS 엔진 없이 (빠름). 실패하면 2차: QuickJS로 유튜브 보안 문제를 풀어서 다시 시도
        var resp: com.yausername.youtubedl_android.YoutubeDLResponse? = null
        var lastError = ""
        for (useJs in listOf(false, true)) {
            if (DownloadManager.stopped(task.id)) return canceled(tmp)
            if (useJs) onProgress(0f, "다른 방법으로 다시 시도 중…")
            formats.clear()
            val req = buildRequest(ctx, task, tmp, useJs)
            try {
                resp = YoutubeDL.getInstance().execute(req, pid) { _, _, line ->
                    // 막 시작하는 순간에 취소하면 여기까지 올 수 있다
                    if (DownloadManager.stopped(task.id)) YoutubeDL.getInstance().destroyProcessById(pid)
                    when {
                        line.startsWith("YTSP ") -> {
                            val p = line.split(' ')
                            if (p.size >= 5) {
                                val fmt = p[1]
                                if (!formats.contains(fmt)) formats.add(fmt)
                                val idx = formats.indexOf(fmt)
                                val done = p[2].toDoubleOrNull() ?: 0.0
                                val total = p[3].toDoubleOrNull() ?: p[4].toDoubleOrNull() ?: 0.0
                                val frac = if (total > 0) (done / total).coerceIn(0.0, 1.0) else 0.0
                                val overall = if (parts == 1) frac * 100
                                else if (idx == 0) frac * 85 else 85 + frac * 15
                                val what = if (task.isAudio) "소리" else if (idx == 0) "영상" else "소리"
                                val mb = String.format("%.1f", done / 1048576.0)
                                val tmb = if (total > 0) String.format(" / %.1f", total / 1048576.0) else ""
                                onProgress(overall.toFloat(), "$what 받는 중 ${mb}${tmb}MB")
                            }
                        }
                        line.startsWith("YTSPP ") -> onProgress(99f, "마무리 중 (영상+소리 합치기)…")
                    }
                }
                break
            } catch (e: YoutubeDL.CanceledException) {
                return canceled(tmp)
            } catch (e: Exception) {
                if (DownloadManager.stopped(task.id)) return canceled(tmp)
                Log.e("Downloader", "failed ${task.videoId} js=$useJs", e)
                lastError = e.message ?: e.toString()
                if (isPermanent(lastError)) break
                // 합치다가 실패한 거면 받은 조각이 잘못됐을 수 있으니 처음부터
                if (lastError.contains("Postprocessing", true) || lastError.contains("ffmpeg", true))
                    tmp.listFiles()?.forEach { it.deleteRecursively() }
            }
        }
        if (resp == null) return Result.Failed(friendlyError(lastError), retry = !isPermanent(lastError))

        val info = HashMap<String, String>()
        resp.out.lineSequence().forEach { l ->
            if (l.startsWith("YTS_")) info[l.substringBefore(':')] = l.substringAfter(':').trim()
        }
        val path = info["YTS_FILE"]
        var file = path?.let { File(it) }?.takeIf { it.exists() }
        if (file == null) {
            file = tmp.listFiles()
                ?.filter { it.isFile && it.extension.lowercase() in MEDIA_EXT }
                ?.maxByOrNull { it.length() }
        }
        if (file == null) {
            tmp.deleteRecursively()
            // 필터에 걸리면 yt-dlp가 아무것도 출력하지 않고 정상 종료한다
            return if (info.containsKey("YTS_TITLE")) Result.Failed("받은 파일을 찾지 못했어요")
            else Result.Skipped("라이브이거나 1시간이 넘는 영상")
        }

        onProgress(99.5f, "앱 폴더에 저장 중…")
        // 목록에서 본 제목(한국어로 번역된 제목일 수 있다)을 그대로 쓴다. 그래야 찾기 쉽다
        val title = task.title.ifBlank { info["YTS_TITLE"].orEmpty() }.ifBlank { task.videoId }
        return try {
            val ext = file.extension.lowercase().ifEmpty { if (task.isAudio) "m4a" else "mp4" }
            val size = file.length()
            val dest = MediaSaver.moveIn(ctx, file, MediaSaver.fileName(title, task.videoId, ext))
            Thumbs.ensure(ctx, task.videoId)
            Result.Ok(
                SavedVideo(
                    videoId = task.videoId,
                    title = title,
                    uri = Uri.fromFile(dest).toString(),
                    isAudio = task.isAudio,
                    sizeBytes = size,
                    savedAt = System.currentTimeMillis(),
                    quality = if (task.isAudio) "audio"
                    else realQuality(info["YTS_NOTE"].orEmpty(), info["YTS_SIZE"].orEmpty(), task.quality),
                    channel = info["YTS_CHANNEL"].orEmpty(),
                    durationMs = ((info["YTS_SECONDS"]?.toDoubleOrNull() ?: 0.0) * 1000).toLong(),
                )
            )
        } catch (e: Exception) {
            Log.e("Downloader", "save failed", e)
            Result.Failed("저장 실패: ${e.message}")
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** 잠시 멈춘 거면 나중에 이어 받게 남겨 두고, 취소한 거면 받던 파일을 지운다 */
    private fun canceled(tmp: File): Result {
        if (tmp.name !in DownloadManager.pendingNames()) tmp.deleteRecursively()
        return Result.Canceled
    }

    private fun buildRequest(ctx: Context, task: Task, tmp: File, useJs: Boolean): YoutubeDLRequest {
        val req = YoutubeDLRequest("https://www.youtube.com/watch?v=${task.videoId}")
        req.addOption("-f", formatFor(task.quality))
        sortFor(task.quality)?.let { req.addOption("-S", it) }
        if (task.isAudio) {
            req.addOption("-x")
            req.addOption("--audio-format", "m4a")
        } else {
            req.addOption("--merge-output-format", "mp4")
        }
        // 이어 받을 때 다른 화질 조각과 섞이지 않게 이름에 화질 번호를 넣는다
        req.addOption("-o", tmp.absolutePath + "/%(id)s.%(format_id)s.%(ext)s")
        req.addOption("--cache-dir", File(ctx.cacheDir, "yt-dlp").absolutePath)
        req.addOption("--no-playlist")
        req.addOption("--no-mtime")
        req.addOption("--newline")
        req.addOption("--no-simulate")
        req.addOption("--progress")
        req.addOption("--concurrent-fragments", "4")   // 조각으로 나뉜 영상은 4조각씩 동시에
        req.addOption("--retries", "10")
        req.addOption("--fragment-retries", "10")
        req.addOption("--socket-timeout", "30")
        req.addOption("--match-filters", if (task.skipLong) "!is_live & duration<?3600" else "!is_live")
        val cmds = arrayListOf(
            "--progress-template",
            "download:YTSP %(info.format_id)s %(progress.downloaded_bytes)s %(progress.total_bytes)s %(progress.total_bytes_estimate)s",
            "--progress-template",
            "postprocess:YTSPP %(progress.postprocessor)s",
            "--print", "before_dl:YTS_TITLE:%(title)s",
            "--print", "before_dl:YTS_CHANNEL:%(channel,uploader|)s",
            "--print", "before_dl:YTS_SECONDS:%(duration|0)s",
            "--print", "before_dl:YTS_NOTE:%(format_note|)s",
            "--print", "before_dl:YTS_SIZE:%(width|0)sx%(height|0)s",
            "--print", "after_move:YTS_FILE:%(filepath)s",
        )
        // 라이브러리가 항상 --js-runtimes quickjs 를 붙이는데, 뒤에 오는 이 옵션이 그걸 끈다
        if (useJs) cmds += listOf("--remote-components", "ejs:github") else cmds += "--no-js-runtimes"
        req.addCommands(cmds)
        return req
    }

    /** 다시 해봐도 소용없는 오류 */
    private fun isPermanent(raw: String): Boolean {
        val s = raw.lowercase()
        return listOf("private video", "members-only", "join this channel", "confirm your age", "video unavailable",
            "has been removed", "no space left", "copyright", "in your country", "will begin in", "premieres in",
            "account associated with this video").any { s.contains(it) }
    }

    private fun friendlyError(raw: String): String {
        val line = raw.lineSequence().lastOrNull { it.contains("ERROR") } ?: raw.lineSequence().lastOrNull { it.isNotBlank() } ?: raw
        val s = line.substringAfter("ERROR: ").trim()
        return when {
            s.contains("Sign in to confirm your age", true) || s.contains("age", true) && s.contains("restrict", true) ->
                "연령 제한 영상이라 받을 수 없어요"
            s.contains("not a bot", true) -> "유튜브가 잠시 막았어요. 조금 있다가 [다시 시도]를 눌러 주세요"
            s.contains("Private video", true) -> "비공개 영상이에요"
            s.contains("members-only", true) || s.contains("Join this channel", true) -> "채널 멤버십 전용 영상이에요"
            s.contains("in your country", true) -> "우리나라에서는 볼 수 없는 영상이에요"
            s.contains("will begin in", true) || s.contains("Premieres in", true) -> "아직 공개되지 않은 영상이에요"
            s.contains("not available", true) || s.contains("unavailable", true) -> "지금은 볼 수 없는 영상이에요"
            s.contains("Unable to download", true) || s.contains("timed out", true) || s.contains("resolve", true) ->
                "인터넷 연결이 불안정해요"
            s.contains("No space", true) -> "휴대폰 저장 공간이 부족해요"
            else -> s.take(160)
        }
    }
}
