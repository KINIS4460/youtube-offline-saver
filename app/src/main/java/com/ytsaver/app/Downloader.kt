package com.ytsaver.app

import android.content.Context
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File

/** yt-dlp로 영상 1개를 받아서 휴대폰 "동영상/유튜브 저장" 폴더에 넣는다. */
object Downloader {
    sealed class Result {
        data class Ok(val saved: SavedVideo) : Result()
        data class Skipped(val reason: String) : Result()
        data class Failed(val error: String) : Result()
        data object Canceled : Result()
    }

    private val MEDIA_EXT = setOf("mp4", "m4a", "webm", "mkv", "mp3", "opus", "mov")

    /** 휴대폰 어디서나 재생되도록 H.264(avc1) + AAC(m4a)를 우선 고른다. */
    fun formatFor(q: String): String {
        if (q == "audio") return "ba[ext=m4a]/ba/b"
        val h = q.toIntOrNull() ?: 720
        return listOf(
            "bv*[vcodec^=avc1][height<=$h]+ba[ext=m4a]",
            "bv*[vcodec^=avc][height<=$h]+ba[ext=m4a]",
            "b[ext=mp4][height<=$h]",
            "bv*[height<=$h]+ba",
            "b[height<=$h]",
            "bv*+ba/b",
        ).joinToString("/")
    }

    fun download(ctx: Context, task: Task, onProgress: (Float, String) -> Unit): Result {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        val tmp = File(base, "tmp/${task.id}")
        tmp.deleteRecursively()
        tmp.mkdirs()

        // 진행률 계산: 영상(앞 85%) → 소리(뒤 15%) 순서로 받는다
        val formats = ArrayList<String>()
        val parts = if (task.isAudio) 1 else 2
        val gen = DownloadManager.cancelGeneration
        onProgress(0f, "영상 정보 확인 중…")

        // 1차: JS 엔진 없이 (빠름). 실패하면 2차: QuickJS로 유튜브 보안 문제를 풀어서 다시 시도
        var resp: com.yausername.youtubedl_android.YoutubeDLResponse? = null
        var lastError = ""
        for (useJs in listOf(false, true)) {
            if (gen != DownloadManager.cancelGeneration) return Result.Canceled.also { tmp.deleteRecursively() }
            if (useJs) onProgress(0f, "다른 방법으로 다시 시도 중…")
            formats.clear()
            val req = buildRequest(ctx, task, tmp, useJs)
            try {
                resp = YoutubeDL.getInstance().execute(req, task.id.toString()) { _, _, line ->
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
                tmp.deleteRecursively()
                return Result.Canceled
            } catch (e: Exception) {
                Log.e("Downloader", "failed ${task.videoId} js=$useJs", e)
                lastError = e.message ?: e.toString()
                if (isPermanent(lastError)) break
                tmp.listFiles()?.forEach { it.deleteRecursively() }
            }
        }
        if (resp == null) {
            tmp.deleteRecursively()
            return Result.Failed(friendlyError(lastError))
        }

        var title = task.title
        var path: String? = null
        resp.out.lineSequence().forEach { l ->
            if (l.startsWith("YTS_TITLE:")) title = l.removePrefix("YTS_TITLE:").trim()
            if (l.startsWith("YTS_FILE:")) path = l.removePrefix("YTS_FILE:").trim()
        }
        var file = path?.let { File(it) }?.takeIf { it.exists() }
        if (file == null) {
            file = tmp.listFiles()
                ?.filter { it.isFile && it.extension.lowercase() in MEDIA_EXT }
                ?.maxByOrNull { it.length() }
        }
        if (file == null) {
            tmp.deleteRecursively()
            // 필터에 걸리면 yt-dlp가 아무것도 출력하지 않고 정상 종료한다
            return if (resp.out.contains("YTS_TITLE:")) Result.Failed("받은 파일을 찾지 못했어요")
            else Result.Skipped("라이브이거나 1시간이 넘는 영상")
        }

        onProgress(99.5f, "휴대폰 동영상 폴더에 저장 중…")
        if (title.isBlank()) title = task.videoId
        return try {
            val saved = MediaSaver.save(ctx, file, title, task.isAudio, task.videoId, task.quality)
            Result.Ok(saved)
        } catch (e: Exception) {
            Log.e("Downloader", "save failed", e)
            Result.Failed("저장 실패: ${e.message}")
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun buildRequest(ctx: Context, task: Task, tmp: File, useJs: Boolean): YoutubeDLRequest {
        val req = YoutubeDLRequest("https://www.youtube.com/watch?v=${task.videoId}")
        req.addOption("-f", formatFor(task.quality))
        if (task.isAudio) {
            req.addOption("-x")
            req.addOption("--audio-format", "m4a")
        } else {
            req.addOption("--merge-output-format", "mp4")
        }
        req.addOption("-o", tmp.absolutePath + "/%(id)s.%(ext)s")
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
            "has been removed", "no space left", "copyright").any { s.contains(it) }
    }

    private fun friendlyError(raw: String): String {
        val line = raw.lineSequence().lastOrNull { it.contains("ERROR") } ?: raw.lineSequence().lastOrNull { it.isNotBlank() } ?: raw
        val s = line.substringAfter("ERROR: ").trim()
        return when {
            s.contains("Sign in to confirm your age", true) || s.contains("age", true) && s.contains("restrict", true) ->
                "연령 제한 영상이라 받을 수 없어요"
            s.contains("not a bot", true) -> "유튜브가 잠시 막았어요. 잠시 후 [실패 다시 시도]를 눌러주세요"
            s.contains("Private video", true) -> "비공개 영상이에요"
            s.contains("members-only", true) || s.contains("Join this channel", true) -> "채널 멤버십 전용 영상이에요"
            s.contains("not available", true) -> "이 영상은 받을 수 없어요 ($s)".take(160)
            s.contains("Unable to download", true) || s.contains("timed out", true) || s.contains("resolve", true) ->
                "인터넷 연결이 불안정해요"
            s.contains("No space", true) -> "휴대폰 저장 공간이 부족해요"
            else -> s.take(160)
        }
    }
}
