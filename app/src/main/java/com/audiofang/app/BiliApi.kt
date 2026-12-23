package com.audiofang.app

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object BiliApi {
    const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Safari/537.36"
    const val REFERER = "https://www.bilibili.com/"

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    class ApiError(msg: String) : Exception(msg)

    data class Page(val page: Int, val part: String, val cid: Long, val duration: Long)
    data class VideoInfo(val bvid: String, val title: String, val pages: List<Page>, val pic: String = "")
    data class Track(
        val id: Int,
        val kind: String, // flac / m4a / mp4
        val baseUrl: String,
        val backupUrls: List<String>,
        val bandwidth: Int,
        val codec: String
    )

    fun cookie(): String {
        val parts = mutableListOf<String>()
        Prefs.buvid.takeIf { it.isNotBlank() }?.let { parts += it }
        Prefs.sessdata.takeIf { it.isNotBlank() }?.let { parts += "SESSDATA=$it" }
        return parts.joinToString("; ")
    }

    fun get(url: String): Response? {
        val rb = Request.Builder().url(url)
            .header("User-Agent", UA)
            .header("Referer", REFERER)
        cookie().takeIf { it.isNotBlank() }?.let { rb.header("Cookie", it) }
        return try { client.newCall(rb.build()).execute() } catch (_: Exception) { null }
    }

    fun ensureBuvid() {
        if (Prefs.buvid.isNotBlank()) return
        try {
            val resp = get("https://api.bilibili.com/x/frontend/finger/spi") ?: return
            resp.use { r ->
                if (!r.isSuccessful) return
                val d = JSONObject(r.body?.string() ?: return).optJSONObject("data") ?: return
                val b3 = d.optString("b_3")
                val b4 = d.optString("b_4")
                if (b3.isNotBlank()) Prefs.buvid = "buvid3=$b3; buvid4=$b4"
            }
        } catch (_: Exception) {
        }
    }

    private fun encode(v: String) = URLEncoder.encode(v, "UTF-8")

    /** 带 412/429 重试的 API 调用，成功返回 data 对象。必须在 IO 线程调用。 */
    fun api(path: String, params: Map<String, String>): JSONObject {
        val qs = params.entries.joinToString("&") { "${it.key}=${encode(it.value)}" }
        val url = "https://api.bilibili.com$path?$qs"
        var lastErr = "网络错误"
        for (attempt in 0 until 4) {
            val resp = get(url)
            if (resp == null) {
                lastErr = "网络错误"
                Thread.sleep(1500)
                continue
            }
            var rateLimited = false
            resp.use { r ->
                if (r.code == 412 || r.code == 429) {
                    lastErr = "被B站限流(${r.code})，稍后重试"
                    Thread.sleep(5000L * (attempt + 1))
                    rateLimited = true
                } else if (!r.isSuccessful) {
                    lastErr = "HTTP ${r.code}"
                } else {
                    val body = r.body?.string() ?: ""
                    val j = try { JSONObject(body) } catch (_: Exception) { throw ApiError("返回数据格式不对") }
                    val code = j.optInt("code", -1)
                    if (code != 0) throw ApiError("接口报错 $code: ${j.optString("message")}")
                    return j.optJSONObject("data") ?: JSONObject()
                }
            }
            if (!rateLimited) break
        }
        throw ApiError(lastErr)
    }

    /** 支持 BV号、av号、完整链接、b23.tv 短链、App 分享文字。返回 (标识, 分P)。 */
    fun parseInput(text: String): Pair<Map<String, String>, Int?> {
        var t = text.trim()
        val short = Regex("https?://b23\\.tv/[A-Za-z0-9]+").find(t)
        if (short != null) {
            val resp = get(short.value) ?: throw ApiError("b23.tv 短链解析失败")
            resp.use { r -> t = r.request.url.toString() }
        }
        val p = Regex("[?&]p=(\\d+)").find(t)?.groupValues?.get(1)?.toInt()
        val bv = Regex("BV[A-Za-z0-9]{10}").find(t)
        if (bv != null) return Pair(mapOf("bvid" to bv.value), p)
        val av = Regex("(?:\\bav|/av)(\\d+)", RegexOption.IGNORE_CASE).find(t)
        if (av != null) return Pair(mapOf("aid" to av.groupValues[1]), p)
        throw ApiError("没找到 BV号 / av号（番剧、课程链接暂不支持）")
    }

    fun view(ident: Map<String, String>): VideoInfo {
        val d = api("/x/web-interface/view", ident)
        val pages = mutableListOf<Page>()
        val arr: JSONArray = d.optJSONArray("pages") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            pages += Page(o.optInt("page", i + 1), o.optString("part"), o.optLong("cid"), o.optLong("duration"))
        }
        if (pages.isEmpty()) throw ApiError("没有拿到分P信息（可能是付费/受限内容）")
        return VideoInfo(d.optString("bvid"), d.optString("title"), pages, d.optString("pic", ""))
    }

    fun playurl(bvid: String, cid: Long): List<Track> {
        val d = api(
            "/x/player/playurl",
            mapOf("bvid" to bvid, "cid" to cid.toString(), "fnval" to "4048", "fourk" to "1")
        )
        val dash = d.optJSONObject("dash") ?: return emptyList()
        val tracks = mutableListOf<Track>()
        dash.optJSONObject("flac")?.optJSONObject("audio")?.let { t ->
            tracks += Track(t.optInt("id"), "flac", t.optString("baseUrl"), backups(t), t.optInt("bandwidth"), t.optString("codecs"))
        }
        val aac = mutableListOf<Track>()
        dash.optJSONArray("audio")?.let { arr ->
            for (i in 0 until arr.length()) {
                val t = arr.getJSONObject(i)
                aac += Track(t.optInt("id"), "m4a", t.optString("baseUrl"), backups(t), t.optInt("bandwidth"), t.optString("codecs"))
            }
        }
        tracks += aac.sortedByDescending { it.bandwidth }
        dash.optJSONObject("dolby")?.optJSONArray("audio")?.let { arr ->
            for (i in 0 until arr.length()) {
                val t = arr.getJSONObject(i)
                tracks += Track(t.optInt("id"), "mp4", t.optString("baseUrl"), backups(t), t.optInt("bandwidth"), t.optString("codecs"))
            }
        }
        return tracks
    }

    private fun backups(t: JSONObject): List<String> {
        val out = mutableListOf<String>()
        t.optJSONArray("backupUrl")?.let { a -> for (i in 0 until a.length()) out += a.optString(i) }
        t.optJSONArray("backup_url")?.let { a -> for (i in 0 until a.length()) out += a.optString(i) }
        return out.filter { it.isNotBlank() }
    }

    // ---------------- 扫码登录 ----------------

    data class QrStart(val url: String, val key: String)

    fun qrGenerate(): QrStart {
        val resp = get("https://passport.bilibili.com/x/passport-login/web/qrcode/generate")
            ?: throw ApiError("网络错误")
        resp.use { r ->
            if (!r.isSuccessful) throw ApiError("HTTP ${r.code}")
            val d = JSONObject(r.body?.string() ?: "").getJSONObject("data")
            return QrStart(d.getString("url"), d.getString("qrcode_key"))
        }
    }

    sealed class QrPoll {
        object Waiting : QrPoll()
        object Scanned : QrPoll()
        object Expired : QrPoll()
        data class Success(val sessdata: String) : QrPoll()
    }

    fun qrPoll(key: String): QrPoll {
        val resp = get("https://passport.bilibili.com/x/passport-login/web/qrcode/poll?qrcode_key=$key")
            ?: return QrPoll.Waiting
        resp.use { r ->
            if (!r.isSuccessful) return QrPoll.Waiting
            val d = JSONObject(r.body?.string() ?: "").getJSONObject("data")
            return when (d.optInt("code")) {
                0 -> {
                    val sc = r.headers("Set-Cookie").joinToString("; ")
                    val m = Regex("SESSDATA=([^;]+)").find(sc)
                    if (m != null) QrPoll.Success(m.groupValues[1])
                    else throw ApiError("登录成功但没拿到 SESSDATA")
                }
                86038 -> QrPoll.Expired
                86090 -> QrPoll.Scanned
                else -> QrPoll.Waiting
            }
        }
    }

    /** true=有效 false=失效 null=暂时无法确认 */
    fun isLoggedIn(): Boolean? {
        return try {
            val resp = get("https://api.bilibili.com/x/web-interface/nav") ?: return null
            resp.use { r ->
                if (!r.isSuccessful) return null
                when (JSONObject(r.body?.string() ?: "").optInt("code", -1)) {
                    0 -> true
                    -101 -> false
                    else -> null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun daysLeft(sessdata: String): Double? {
        return try {
            val exp = URLDecoder.decode(sessdata, "UTF-8").split(",")[1].toLong()
            (exp - System.currentTimeMillis() / 1000) / 86400.0
        } catch (_: Exception) {
            null
        }
    }
}
