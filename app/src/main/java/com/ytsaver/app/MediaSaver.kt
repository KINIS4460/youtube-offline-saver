package com.ytsaver.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException

/**
 * 받은 파일을 휴대폰 공용 폴더로 옮긴다.
 *  - 영상: 내장 메모리/Movies/유튜브 저장/   (갤러리 앱에서 바로 보임)
 *  - 소리: 내장 메모리/Music/유튜브 저장/
 */
object MediaSaver {
    const val FOLDER = "유튜브 저장"

    private fun sanitize(s: String): String =
        s.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").replace(Regex("\\s+"), " ").trim().take(80)

    fun save(
        ctx: Context, src: File, title: String, isAudio: Boolean, videoId: String, quality: String,
    ): SavedVideo {
        val ext = src.extension.lowercase().ifEmpty { if (isAudio) "m4a" else "mp4" }
        val name = "${sanitize(title)} [$videoId].$ext"
        val mime = when {
            isAudio -> if (ext == "mp3") "audio/mpeg" else "audio/mp4"
            ext == "webm" -> "video/webm"
            ext == "mkv" -> "video/x-matroska"
            else -> "video/mp4"
        }
        val size = src.length()

        if (Build.VERSION.SDK_INT >= 29) {
            val cr = ctx.contentResolver
            val collection = if (isAudio) MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val dir = (if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES) + "/" + FOLDER
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, dir)
                put(MediaStore.MediaColumns.TITLE, title)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = cr.insert(collection, values) ?: throw IOException("동영상 폴더에 파일을 만들 수 없어요")
            try {
                cr.openOutputStream(uri)?.use { out ->
                    src.inputStream().use { it.copyTo(out, 1 shl 16) }
                } ?: throw IOException("파일 쓰기 실패")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                cr.update(uri, values, null, null)
            } catch (e: Exception) {
                try { cr.delete(uri, null, null) } catch (_: Exception) {}
                throw e
            }
            return SavedVideo(videoId, title, uri.toString(), isAudio, size, System.currentTimeMillis(), quality)
        } else {
            @Suppress("DEPRECATION")
            val root = Environment.getExternalStoragePublicDirectory(
                if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
            )
            val dir = File(root, FOLDER).apply { mkdirs() }
            val dest = File(dir, name)
            src.inputStream().use { input -> dest.outputStream().use { input.copyTo(it, 1 shl 16) } }
            MediaScannerConnection.scanFile(ctx, arrayOf(dest.absolutePath), arrayOf(mime), null)
            return SavedVideo(videoId, title, Uri.fromFile(dest).toString(), isAudio, size, System.currentTimeMillis(), quality)
        }
    }

    /** 휴대폰에서 파일 삭제. 성공하면 true */
    fun delete(ctx: Context, v: SavedVideo): Boolean {
        val uri = Uri.parse(v.uri)
        return try {
            if (uri.scheme == "file") {
                val f = File(uri.path ?: return false)
                !f.exists() || f.delete()
            } else {
                ctx.contentResolver.delete(uri, null, null) >= 0
            }
        } catch (e: Exception) {
            false
        }
    }

    fun exists(ctx: Context, v: SavedVideo): Boolean {
        val uri = Uri.parse(v.uri)
        return try {
            if (uri.scheme == "file") File(uri.path ?: return false).exists()
            else ctx.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (e: Exception) {
            false
        }
    }
}
