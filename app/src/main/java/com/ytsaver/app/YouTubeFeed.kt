package com.ytsaver.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 유튜브 목록 가져오기 (InnerTube API — 유튜브 웹사이트가 내부에서 쓰는 방식)
 *  - home():    로그인한 계정의 홈 화면 추천 영상
 *  - related(): 특정 영상 옆에 뜨는 "다음 볼 영상" (로그인 없이도 됨)
 * 쿠키는 앱 안 유튜브 화면(WebView)에서 로그인한 것을 그대로 쓴다.
 */
object YouTubeFeed {
    private const val ORIGIN = "https://www.youtube.com"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val MAX_PAGES = 40
    private const val HISTORY_PAGES = 15

    class FeedException(msg: String) : Exception(msg)

    private data class Cfg(
        val clientVersion: String,
        val visitorData: String?,
        val loggedIn: Boolean,
        val sessionIndex: String,
        val pageId: String?,
    )

    private class Item(
        val videoId: String, val title: String, val durationSec: Int?, val live: Boolean,
        val watched: Boolean,   // 썸네일에 빨간 "본 만큼" 막대가 있는 영상
    )

    /** @param skippedWatched 이미 본 영상이라 뺀 개수 */
    class Result(val items: List<FeedItem>, val skippedWatched: Int)

    /** onProgress 에 이 값이 오면 "시청 기록 확인 중" */
    const val CHECKING_HISTORY = -1

    fun parseCookies(cookie: String?): Map<String, String> =
        cookie?.split(';')?.mapNotNull {
            val i = it.indexOf('=')
            if (i <= 0) null else it.substring(0, i).trim() to it.substring(i + 1).trim()
        }?.toMap() ?: emptyMap()

    fun isLoggedIn(cookie: String?): Boolean {
        val c = parseCookies(cookie)
        return c.containsKey("SAPISID") || c.containsKey("__Secure-3PAPISID")
    }

    /**
     * @param count  새로 받을 영상 개수
     * @param accept 이 영상을 개수에 넣을지 (이미 저장한 영상 제외 등)
     */
    fun home(
        cookie: String?, count: Int, skipLong: Boolean, skipWatched: Boolean,
        accept: (String) -> Boolean, onProgress: (Int) -> Unit,
    ): Result {
        if (!isLoggedIn(cookie)) throw FeedException("로그인이 필요해요")
        val cfg = loadConfig(cookie)
        if (!cfg.loggedIn) throw FeedException("로그인 정보를 확인하지 못했어요. 앱 안 유튜브에서 다시 로그인해 주세요")
        val hist = if (skipWatched) history(cfg, cookie, onProgress) else emptySet()
        return paginate("browse", JSONObject().put("browseId", "FEwhat_to_watch"), cfg, cookie, count, skipLong,
            skipWatched, hist, null, accept, onProgress)
    }

    fun related(
        videoId: String, cookie: String?, count: Int, skipLong: Boolean, skipWatched: Boolean,
        accept: (String) -> Boolean, onProgress: (Int) -> Unit,
    ): Result {
        val cfg = loadConfig(cookie)
        val hist = if (skipWatched && cfg.loggedIn) history(cfg, cookie, onProgress) else emptySet()
        return paginate("next", JSONObject().put("videoId", videoId), cfg, cookie, count, skipLong,
            skipWatched, hist, videoId, accept, onProgress)
    }

    /**
     * 내 유튜브 시청 기록(최근 것부터 최대 HISTORY_PAGES 페이지)의 영상 ID.
     * 실패해도 다운로드는 계속되도록 빈 목록을 돌려준다.
     */
    private fun history(cfg: Cfg, cookie: String?, onProgress: (Int) -> Unit): Set<String> {
        if (!cfg.loggedIn) return emptySet()
        onProgress(CHECKING_HISTORY)
        val ids = HashSet<String>()
        try {
            var body = JSONObject().put("browseId", "FEhistory")
            for (page in 0 until HISTORY_PAGES) {
                val resp = post("browse", body, cfg, cookie)
                val items = ArrayList<Item>()
                val conts = ArrayList<Pair<Int, String>>()
                walk(resp, items, conts)
                items.forEach { ids.add(it.videoId) }
                val token = conts.maxByOrNull { it.first }?.second ?: break
                body = JSONObject().put("continuation", token)
            }
        } catch (e: Exception) {
            android.util.Log.w("YouTubeFeed", "history failed", e)
        }
        android.util.Log.i("YouTubeFeed", "history ids: ${ids.size}")
        return ids
    }

    private fun paginate(
        endpoint: String, first: JSONObject, cfg: Cfg, cookie: String?, count: Int, skipLong: Boolean,
        skipWatched: Boolean, history: Set<String>,
        excludeId: String?, accept: (String) -> Boolean, onProgress: (Int) -> Unit,
    ): Result {
        val out = LinkedHashMap<String, FeedItem>()
        val seen = HashSet<String>()
        var skippedWatched = 0
        excludeId?.let { seen.add(it) }
        var body = first
        var pages = 0
        while (out.size < count && pages < MAX_PAGES) {
            pages++
            val resp = post(endpoint, body, cfg, cookie)
            val items = ArrayList<Item>()
            val conts = ArrayList<Pair<Int, String>>()
            walk(resp, items, conts)
            for (it in items) {
                if (!seen.add(it.videoId)) continue
                if (it.live) continue
                if (skipLong && (it.durationSec ?: 0) >= 3600) continue
                if (skipWatched && (it.watched || it.videoId in history)) { skippedWatched++; continue }
                if (!accept(it.videoId)) continue
                out[it.videoId] = FeedItem(it.videoId, it.title)
                if (out.size >= count) break
            }
            onProgress(out.size)
            // 영상 목록 바로 뒤에 있는 "더 보기" 토큰을 고른다 (댓글 쪽 토큰 제외)
            val token = conts.maxByOrNull { it.first }?.second ?: break
            body = JSONObject().put("continuation", token)
        }
        return Result(out.values.toList(), skippedWatched)
    }

    // ---- 응답 JSON에서 영상 찾기 ----

    private val SKIP = setOf(
        "reelShelfRenderer", "shortsLockupViewModel", "reelItemRenderer", "adSlotRenderer",
        "promotedSparklesWebRenderer", "compactPromotedVideoRenderer", "promotedVideoRenderer",
        "playlistRenderer", "compactPlaylistRenderer", "compactRadioRenderer", "radioRenderer",
        "compactMovieRenderer", "engagementPanels", "frameworkUpdates",
    )
    private val VIDEO_RENDERERS = setOf(
        "videoRenderer", "compactVideoRenderer", "gridVideoRenderer", "videoWithContextRenderer",
    )
    private val DURATION_RE = Regex("\"(?:text|simpleText)\":\"((?:\\d{1,2}:)?\\d{1,2}:\\d{2})\"")

    private fun walk(node: Any?, items: MutableList<Item>, conts: MutableList<Pair<Int, String>>) {
        when (node) {
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k in SKIP) continue
                    val v = node.opt(k)
                    if (k in VIDEO_RENDERERS && v is JSONObject && v.has("videoId")) {
                        items.add(fromRenderer(v)); continue
                    }
                    if (k == "lockupViewModel" && v is JSONObject) {
                        if (v.optString("contentType") == "LOCKUP_CONTENT_TYPE_VIDEO" && v.optString("contentId").isNotEmpty()) {
                            items.add(fromLockup(v))
                        }
                        continue
                    }
                    if (k == "continuationItemRenderer" && v is JSONObject) {
                        findToken(v)?.let { conts.add(items.size to it) }
                        continue
                    }
                    walk(v, items, conts)
                }
            }
            is JSONArray -> for (i in 0 until node.length()) walk(node.opt(i), items, conts)
        }
    }

    private fun findToken(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("continuationCommand")?.optString("token")?.takeIf { it.isNotEmpty() }?.let { return it }
                val keys = node.keys()
                while (keys.hasNext()) findToken(node.opt(keys.next()))?.let { return it }
            }
            is JSONArray -> for (i in 0 until node.length()) findToken(node.opt(i))?.let { return it }
        }
        return null
    }

    private fun parseDuration(s: String): Int? {
        val m = DURATION_RE.find(s) ?: return null
        return m.groupValues[1].split(':').fold(0) { acc, p -> acc * 60 + (p.toIntOrNull() ?: 0) }
    }

    /** 썸네일 아래 빨간 "본 만큼" 막대 (예전 방식 / 새 방식) */
    private fun isWatched(s: String) =
        s.contains("thumbnailOverlayResumePlaybackRenderer") || s.contains("thumbnailOverlayProgressBarViewModel")

    private fun isLive(s: String) =
        s.contains("BADGE_STYLE_TYPE_LIVE_NOW") || s.contains("THUMBNAIL_OVERLAY_BADGE_STYLE_LIVE") ||
            s.contains("\"style\":\"LIVE\"") || s.contains("UPCOMING")

    private fun fromLockup(v: JSONObject): Item {
        val s = v.toString()
        val title = v.optJSONObject("metadata")?.optJSONObject("lockupMetadataViewModel")
            ?.optJSONObject("title")?.optString("content") ?: ""
        return Item(v.getString("contentId"), title, parseDuration(s), isLive(s), isWatched(s))
    }

    private fun fromRenderer(v: JSONObject): Item {
        val s = v.toString()
        val t = v.optJSONObject("title") ?: v.optJSONObject("headline")
        val title = t?.optString("simpleText")?.takeIf { it.isNotEmpty() }
            ?: t?.optJSONArray("runs")?.let { r -> (0 until r.length()).joinToString("") { r.getJSONObject(it).optString("text") } }
            ?: ""
        val len = v.optJSONObject("lengthText")?.let { lt ->
            lt.optString("simpleText").ifEmpty { lt.optJSONArray("runs")?.optJSONObject(0)?.optString("text") ?: "" }
        }
        val dur = if (!len.isNullOrEmpty()) parseDuration("\"text\":\"$len\"") else parseDuration(s)
        return Item(v.getString("videoId"), title, dur, isLive(s), isWatched(s))
    }

    // ---- 네트워크 ----

    private fun loadConfig(cookie: String?): Cfg {
        val html = request("$ORIGIN/?hl=ko&persist_hl=1", null, cookie, null)
        fun find(key: String) = Regex("\"$key\":\"([^\"]*)\"").find(html)?.groupValues?.get(1)
        val ver = find("INNERTUBE_CLIENT_VERSION") ?: "2.20261201.00.00"
        val logged = Regex("\"LOGGED_IN\":(true|false)").find(html)?.groupValues?.get(1) == "true"
        val session = Regex("\"SESSION_INDEX\":\"?(\\d+)").find(html)?.groupValues?.get(1) ?: "0"
        return Cfg(ver, find("VISITOR_DATA"), logged, session, find("DELEGATED_SESSION_ID"))
    }

    private fun sha1Hex(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun authHeader(cookie: String?): String? {
        val c = parseCookies(cookie)
        val ts = System.currentTimeMillis() / 1000
        val parts = ArrayList<String>()
        (c["SAPISID"] ?: c["__Secure-3PAPISID"])?.let { parts.add("SAPISIDHASH ${ts}_${sha1Hex("$ts $it $ORIGIN")}") }
        c["__Secure-1PAPISID"]?.let { parts.add("SAPISID1PHASH ${ts}_${sha1Hex("$ts $it $ORIGIN")}") }
        c["__Secure-3PAPISID"]?.let { parts.add("SAPISID3PHASH ${ts}_${sha1Hex("$ts $it $ORIGIN")}") }
        return if (parts.isEmpty()) null else parts.joinToString(" ")
    }

    private fun post(endpoint: String, body: JSONObject, cfg: Cfg, cookie: String?): JSONObject {
        val client = JSONObject()
            .put("clientName", "WEB").put("clientVersion", cfg.clientVersion)
            .put("hl", "ko").put("gl", "KR")
        cfg.visitorData?.let { client.put("visitorData", it) }
        val ctx = JSONObject().put("client", client)
        body.put("context", ctx)
        val headers = HashMap<String, String>()
        headers["Content-Type"] = "application/json"
        headers["X-Youtube-Client-Name"] = "1"
        headers["X-Youtube-Client-Version"] = cfg.clientVersion
        headers["Origin"] = ORIGIN
        headers["X-Origin"] = ORIGIN
        cfg.visitorData?.let { headers["X-Goog-Visitor-Id"] = it }
        if (cookie != null && isLoggedIn(cookie)) {
            authHeader(cookie)?.let { headers["Authorization"] = it }
            headers["X-Goog-AuthUser"] = cfg.sessionIndex
            cfg.pageId?.let { headers["X-Goog-PageId"] = it }
        }
        val txt = request("$ORIGIN/youtubei/v1/$endpoint?prettyPrint=false", body.toString(), cookie, headers)
        return JSONObject(txt)
    }

    private fun request(url: String, postBody: String?, cookie: String?, headers: Map<String, String>?): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 20000
            conn.readTimeout = 30000
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Accept-Language", "ko-KR,ko;q=0.9,en;q=0.8")
            if (!cookie.isNullOrEmpty()) conn.setRequestProperty("Cookie", cookie)
            headers?.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (postBody != null) {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.outputStream.use { it.write(postBody.toByteArray()) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw FeedException("유튜브 응답 오류 ($code)")
            return text
        } finally {
            conn.disconnect()
        }
    }
}
