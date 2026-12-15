package com.ytsaver.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** 유튜브 썸네일을 작게 줄여 앱 안에 저장해 둔다 (인터넷 없어도 목록이 예쁘게 보이도록) */
object Thumbs {
    private const val WIDTH = 640
    private val ID = Regex("[A-Za-z0-9_-]{11}")

    fun file(ctx: Context, videoId: String) = File(File(ctx.filesDir, "thumbs"), "$videoId.jpg")

    /** 이미 있으면 그대로 두고, 없으면 받아온다. 인터넷이 없으면 조용히 실패한다. */
    fun ensure(ctx: Context, videoId: String): Boolean {
        val f = file(ctx, videoId)
        if (f.length() > 0) return true
        if (!ID.matches(videoId)) return false
        for (name in listOf("hq720", "mqdefault")) {
            try {
                val c = URL("https://i.ytimg.com/vi/$videoId/$name.jpg").openConnection() as HttpURLConnection
                c.connectTimeout = 8000; c.readTimeout = 8000
                val bytes = try {
                    if (c.responseCode != 200) continue
                    c.inputStream.use { it.readBytes() }
                } finally {
                    c.disconnect()
                }
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
                val small = if (bmp.width > WIDTH) Bitmap.createScaledBitmap(bmp, WIDTH, WIDTH * bmp.height / bmp.width, true) else bmp
                f.parentFile?.mkdirs()
                val tmp = File(f.path + ".tmp")
                tmp.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 82, it) }
                return tmp.renameTo(f)
            } catch (e: Exception) {
                Log.w("Thumbs", "$videoId $name: ${e.message}")
            }
        }
        return false
    }

    /** 목록에도 시청 기록에도 없는 영상의 썸네일은 지운다 */
    fun prune(ctx: Context) {
        val used = Library.all().mapTo(HashSet()) { it.videoId }
        History.all().forEach { used.add(it.videoId) }
        File(ctx.filesDir, "thumbs").listFiles()?.forEach {
            if (it.name.substringBefore('.') !in used) it.delete()
        }
    }
}
