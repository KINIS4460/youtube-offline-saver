package com.ytsaver.app

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.util.Log
import java.io.File
import java.io.IOException

/**
 * 예전에 받은 영상을 보관함에 넣는다. 사용자가 폴더를 직접 골라 줘야 읽을 수 있다(안드로이드 규칙).
 *  - 예전 버전이 갤러리 쪽(Movies/유튜브 저장)에 둔 영상: 앱 전용 폴더로 옮긴다
 *  - 앱을 다시 깔아서 남아 있는 앱 전용 폴더(Download/유튜브 저장): 파일은 그대로 두고 목록에만 넣는다
 * 이 앱이 붙인 파일 이름 "제목 [영상번호].mp4"만 알아본다.
 */
object Importer {
    private const val TAG = "Importer"
    private const val AUTHORITY = "com.android.externalstorage.documents"
    private val AUDIO = setOf("m4a", "mp3", "opus", "ogg", "aac", "wav", "flac")

    /** 앱을 켠 뒤로 이미 살펴본 곳 */
    private val visited = HashSet<String>()

    /** 앱을 처음 켤 때, 앱 전용 폴더가 벌써 있는지 봐 둔다 (지웠다 다시 깐 경우) */
    fun checkFirstRun(ctx: Context) {
        val prefs = Prefs.get(ctx)
        if (prefs.oldFolder == null) prefs.oldFolder = dir("Download").isDirectory
    }

    /**
     * 전에 받은 영상이 있을 만한 곳 (휴대폰에 실제로 '유튜브 저장' 폴더가 있는 곳만).
     * 앱은 폴더가 있는지까지만 알 수 있고, 안에 든 파일은 사용자가 허락해야 볼 수 있다.
     */
    fun places(ctx: Context): List<String> = listOf("Download", "Movies", "Music").filter {
        it !in visited && (it != "Download" || Prefs.get(ctx).oldFolder == true) && dir(it).isDirectory
    }

    @Suppress("DEPRECATION")
    private fun dir(place: String) = File(Environment.getExternalStorageDirectory(), "$place/${MediaSaver.FOLDER}")

    /** 폴더 고르는 화면이 처음에 보여줄 곳 */
    fun startAt(place: String?): Uri = DocumentsContract.buildDocumentUri(
        AUTHORITY, if (place == null) "primary:" else "primary:$place/${MediaSaver.FOLDER}",
    )

    class Result(val added: Int, val known: Int, val failed: Int)

    private class Found(val uri: Uri, val name: String, val size: Long, val modified: Long)

    fun run(ctx: Context, tree: Uri, stopped: () -> Boolean, onProgress: (Int, Int, String) -> Unit): Result {
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val ours = rootId.substringAfter(':').trim('/').equals("Download/${MediaSaver.FOLDER}", ignoreCase = true)
        if (ours) {
            ctx.contentResolver.takePersistableUriPermission(
                tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        val files = ArrayList<Found>()
        list(ctx, tree, rootId, 0, files)
        var added = 0
        var known = 0
        var failed = 0
        for ((i, f) in files.withIndex()) {
            if (stopped()) break
            val (title, id) = MediaSaver.parseName(f.name) ?: continue
            onProgress(i + 1, files.size, title)
            val audio = f.name.substringAfterLast('.').lowercase() in AUDIO
            if (Library.contains(id, audio)) {
                known++
                continue
            }
            try {
                val uri = if (ours) f.uri else {
                    val dest = MediaSaver.copyIn(ctx, f.name) {
                        ctx.contentResolver.openInputStream(f.uri) ?: throw IOException("파일을 열 수 없어요")
                    }
                    if (f.size > 0 && dest.length() != f.size) {
                        dest.delete()
                        throw IOException("크기가 달라요")
                    }
                    Uri.fromFile(dest)
                }
                val (duration, quality) = info(ctx, uri, audio)
                Thumbs.ensure(ctx, id)
                Library.add(
                    SavedVideo(
                        id, title, uri.toString(), audio, f.size,
                        if (f.modified > 0) f.modified else System.currentTimeMillis(), quality, durationMs = duration,
                    )
                )
                added++
                // 다 옮긴 다음에만 원래 파일을 지운다
                if (!ours) try { DocumentsContract.deleteDocument(ctx.contentResolver, f.uri) } catch (e: Exception) { Log.w(TAG, "delete source", e) }
            } catch (e: Exception) {
                Log.w(TAG, f.name, e)
                failed++
            }
        }
        if (!stopped() && failed == 0) {
            val (place, rest) = rootId.substringAfter(':').trim('/').let { it.substringBefore('/') to it.substringAfter('/', "") }
            if (rest == MediaSaver.FOLDER) visited.add(place)
            if (ours) Prefs.get(ctx).oldFolder = false
        }
        return Result(added, known, failed)
    }

    /** 고른 폴더와 그 안쪽 폴더 두 단계까지 살펴본다 */
    private fun list(ctx: Context, tree: Uri, dirId: String, depth: Int, out: MutableList<Found>) {
        val dirs = ArrayList<String>()
        ctx.contentResolver.query(
            DocumentsContract.buildChildDocumentsUriUsingTree(tree, dirId),
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            ),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val name = c.getString(1) ?: continue
                if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) dirs.add(id)
                else if (MediaSaver.parseName(name) != null)
                    out.add(Found(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, c.getLong(3), c.getLong(4)))
            }
        }
        if (depth < 2) dirs.forEach { list(ctx, tree, it, depth + 1, out) }
    }

    /** 길이(ms)와 화질 */
    private fun info(ctx: Context, uri: Uri, audio: Boolean): Pair<Long, String> {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, uri)
            fun num(key: Int) = r.extractMetadata(key)?.toLongOrNull() ?: 0L
            num(MediaMetadataRetriever.METADATA_KEY_DURATION) to if (audio) "audio" else Downloader.labelFor(
                num(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt(), num(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt(),
            )
        } catch (e: Exception) {
            0L to if (audio) "audio" else "720"
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }
}
