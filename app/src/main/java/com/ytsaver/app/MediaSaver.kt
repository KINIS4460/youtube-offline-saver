package com.ytsaver.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * 받은 파일을 앱 전용 폴더에 넣는다: 내장 저장공간/Download/유튜브 저장/
 *  - 폴더에 .nomedia 파일을 같이 둬서 갤러리·음악 앱에는 안 나온다. "내 파일" 앱에서는 보인다.
 *  - 안드로이드 11 이상은 권한 없이, 10 이하는 저장공간 권한으로 쓴다.
 */
object MediaSaver {
    const val FOLDER = "유튜브 저장"
    const val WHERE = "내장 저장공간 > Download > 유튜브 저장"
    private const val TAG = "MediaSaver"
    private const val PART = ".part"

    private fun publicFolder() =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)

    /** 공용 Download 폴더를 못 쓰는 휴대폰을 위한 예비 폴더 (앱을 지우면 같이 지워짐) */
    private fun privateFolder(ctx: Context) = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, FOLDER)

    private fun prepare(dir: File): File {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("폴더를 만들 수 없어요: $dir")
        val nomedia = File(dir, ".nomedia")
        try {
            if (!nomedia.exists()) nomedia.createNewFile()
        } catch (e: Exception) {
            Log.w(TAG, "nomedia", e)   // 앱을 지웠다 다시 깔면 예전 파일이 이미 있어서 실패할 수 있다 (괜찮음)
        }
        return dir
    }

    /** 앱을 켤 때: 옮기다 만 조각 파일 치우기 */
    fun cleanLeftovers(ctx: Context) {
        for (d in listOf(publicFolder(), privateFolder(ctx))) {
            d.listFiles()?.filter { it.name.endsWith(PART) }?.forEach { it.delete() }
        }
    }

    fun freeBytes(ctx: Context): Long = try {
        StatFs((ctx.getExternalFilesDir(null) ?: ctx.filesDir).path).availableBytes
    } catch (e: Exception) {
        -1L
    }

    /** 남은 공간이 500MB도 안 되면 더 받지 않는다 */
    fun lowSpace(ctx: Context): Boolean = freeBytes(ctx) in 0 until 500L * 1024 * 1024

    /** 파일 이름으로 쓸 수 있게 다듬기. 한글은 3바이트라 이름 길이 제한(255바이트)을 넘지 않게 바이트로 자른다. */
    private fun sanitize(s: String): String {
        val t = s.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").replace(Regex("\\s+"), " ").trim().trimStart('.')
        val sb = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < t.length) {
            val cp = t.codePointAt(i)
            val ch = String(Character.toChars(cp))
            bytes += ch.toByteArray().size
            if (bytes > 180) break
            sb.append(ch)
            i += ch.length
        }
        return sb.toString().trim().ifEmpty { "영상" }
    }

    fun fileName(title: String, videoId: String, ext: String) = "${sanitize(title)} [$videoId].$ext"

    /** 이 앱이 만든 파일 이름에서 제목과 영상 번호를 읽는다: "제목 [영상번호].mp4" */
    fun parseName(name: String): Pair<String, String>? =
        Regex("^(.*?)\\s*\\[([A-Za-z0-9_-]{11})](?:\\s*\\(\\d+\\))?\\.[A-Za-z0-9]{2,4}$").find(name)
            ?.let { it.groupValues[1].ifBlank { it.groupValues[2] } to it.groupValues[2] }

    fun mimeOf(name: String, audio: Boolean): String = when (name.substringAfterLast('.').lowercase()) {
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "opus", "ogg" -> "audio/ogg"
        "webm" -> if (audio) "audio/webm" else "video/webm"
        "mkv" -> "video/x-matroska"
        else -> if (audio) "audio/mp4" else "video/mp4"
    }

    /** 다 받은 임시 파일을 앱 전용 폴더로 옮긴다 */
    fun moveIn(ctx: Context, src: File, name: String): File =
        place(ctx, name, rename = { src.renameTo(it) }, open = { src.inputStream() })

    /** 다른 곳에 있는 파일을 앱 전용 폴더로 복사한다 (예전 버전에서 받은 영상 가져오기) */
    fun copyIn(ctx: Context, name: String, open: () -> InputStream): File =
        place(ctx, name, rename = { false }, open = open)

    private fun place(ctx: Context, name: String, rename: (File) -> Boolean, open: () -> InputStream): File {
        var last: Exception? = null
        for (dir in listOf(publicFolder(), privateFolder(ctx))) {
            try {
                prepare(dir)
                // 같은 저장소면 이름만 바꿔서 바로 끝난다
                freeNames(dir, name).firstOrNull(rename)?.let { return it }
                // 안 되면 조각 파일로 복사한 다음, 다 쓰고 나서 제 이름으로 바꾼다 (중간에 꺼져도 깨진 영상이 안 남게)
                val part = File(dir, "$name.${System.nanoTime().toString(36)}$PART")
                try {
                    open().use { input ->
                        part.outputStream().use { out ->
                            input.copyTo(out, 1 shl 18)
                            out.fd.sync()
                        }
                    }
                    return freeNames(dir, name).firstOrNull { part.renameTo(it) }
                        ?: throw IOException("파일 이름을 바꾸지 못했어요")
                } catch (e: Exception) {
                    part.delete()
                    throw e
                }
            } catch (e: Exception) {
                Log.w(TAG, "place in $dir", e)
                if (e.message?.contains("ENOSPC") == true) throw IOException("휴대폰 저장 공간이 부족해요")
                last = e
            }
        }
        throw last ?: IOException("저장할 폴더가 없어요")
    }

    /** 아직 없는 이름들: 이름.mp4, 이름 (2).mp4, 이름 (3).mp4 … */
    private fun freeNames(dir: File, name: String): Sequence<File> {
        val base = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.')
        return sequenceOf(File(dir, name)).plus((2..9).asSequence().map { File(dir, "$base ($it).$ext") })
            .filter { !it.exists() }
    }

    /** 휴대폰에서 파일 삭제. 성공하면 true */
    fun delete(ctx: Context, uriText: String): Boolean {
        val uri = Uri.parse(uriText)
        return try {
            when {
                uri.scheme == "file" -> File(uri.path ?: return false).let { !it.exists() || it.delete() }
                DocumentsContract.isDocumentUri(ctx, uri) -> DocumentsContract.deleteDocument(ctx.contentResolver, uri)
                else -> ctx.contentResolver.delete(uri, null, null) >= 0
            }
        } catch (e: Exception) {
            Log.w(TAG, "delete $uri", e)
            !exists(ctx, uriText)
        }
    }

    fun exists(ctx: Context, uriText: String): Boolean {
        val uri = Uri.parse(uriText)
        return try {
            if (uri.scheme == "file") File(uri.path ?: return false).exists()
            else ctx.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (e: Exception) {
            false
        }
    }

    /** 다른 앱에 넘겨줄 수 있는 주소 */
    fun shareUri(ctx: Context, v: SavedVideo): Uri {
        val uri = Uri.parse(v.uri)
        return if (uri.scheme == "file") FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", File(uri.path!!)) else uri
    }

    fun open(ctx: Context, v: SavedVideo): InputStream =
        ctx.contentResolver.openInputStream(Uri.parse(v.uri)) ?: throw IOException("파일을 열 수 없어요")

    /** 길이(ms). 못 읽으면 0 */
    fun durationOf(ctx: Context, uriText: String): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, Uri.parse(uriText))
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }

    /** [갤러리에 복사]: 갤러리에서도 보고 싶은 영상만 Movies(소리는 Music)/유튜브 저장 에 한 벌 더 넣는다 */
    fun copyToGallery(ctx: Context, v: SavedVideo) {
        val ext = (Uri.parse(v.uri).lastPathSegment ?: "").substringAfterLast('.', if (v.isAudio) "m4a" else "mp4")
        val name = fileName(v.title, v.videoId, ext)
        val mime = mimeOf(name, v.isAudio)
        val root = if (v.isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
        if (Build.VERSION.SDK_INT >= 29) {
            val cr = ctx.contentResolver
            val collection = if (v.isAudio) MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$root/$FOLDER")
                put(MediaStore.MediaColumns.TITLE, v.title)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = cr.insert(collection, values) ?: throw IOException("갤러리에 파일을 만들 수 없어요")
            try {
                cr.openOutputStream(uri)?.use { out -> open(ctx, v).use { it.copyTo(out, 1 shl 18) } }
                    ?: throw IOException("파일 쓰기 실패")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                cr.update(uri, values, null, null)
            } catch (e: Exception) {
                try { cr.delete(uri, null, null) } catch (_: Exception) {}
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(root), FOLDER).apply { mkdirs() }
            val dest = freeNames(dir, name).first()
            open(ctx, v).use { input -> dest.outputStream().use { input.copyTo(it, 1 shl 18) } }
            MediaScannerConnection.scanFile(ctx, arrayOf(dest.absolutePath), arrayOf(mime), null)
        }
    }
}
