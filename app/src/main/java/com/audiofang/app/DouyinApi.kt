package com.audiofang.app

import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

object DouyinApi {
    const val DY_UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"
    private const val DOUYIN_REFERER = "https://www.douyin.com/"

    class ApiError(msg: String) : Exception(msg)

    data class Episode(val url: String, val name: String)
    data class Collection(val name: String, val episodes: List<Episode>, val note: String?)

    /** 带cookie抓取：返回 (最终链接, 状态码, 正文)。 */
    fun fetch(url: String): Triple<String, Int, String> {
        val rb = Request.Builder().url(url)
            .header("User-Agent", DY_UA)
            .header("Referer", DOUYIN_REFERER)
        Prefs.dyCookie.takeIf { it.isNotBlank() }?.let { rb.header("Cookie", it) }
        return try {
            BiliApi.client.newCall(rb.build()).execute().use { r ->
                Triple(r.request.url.toString(), r.code, r.body?.string() ?: "")
            }
        } catch (e: Exception) {
            Triple(url, 0, e.message ?: "")
        }
    }

    fun plainFetch(url: String): String {
        return try {
            val rb = Request.Builder().url(url).header("User-Agent", DY_UA)
            BiliApi.client.newCall(rb.build()).execute().use { r ->
                if (!r.isSuccessful) "" else (r.body?.string() ?: "").take(3_000_000)
            }
        } catch (_: Exception) {
            ""
        }
    }

    /** 粘贴内容 → 一行 Cookie（支持 Netscape 全文或一行格式，与原脚本一致）。 */
    /** 粘贴内容 → 一行 Cookie（JSON / Netscape 全文 / 多行 / 单行），清除控制字符。 */
    fun cookieHeader(text: String, domainFilter: String? = null): String {
        val t = text.trim()
        if (t.isEmpty()) return ""
        val pairs = mutableListOf<Pair<String, String>>()
        if (t.startsWith("[") || t.startsWith("{")) {
            try {
                val arr: JSONArray = if (t.startsWith("[")) JSONArray(t)
                else JSONObject(t).optJSONArray("cookies") ?: JSONArray()
                val withDomain = mutableListOf<Triple<String, String, String>>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val name = o.optString("name").trim()
                    val value = o.optString("value")
                    val domain = o.optString("domain")
                    if (name.isBlank()) continue
                    withDomain += Triple(name, value, domain)
                }
                val hit = withDomain.count { it.third.contains(domainFilter ?: "", true) }
                for ((name, value, domain) in withDomain) {
                    if (domainFilter != null && hit > 0 && !domain.contains(domainFilter, true)) continue
                    pairs += Pair(name, value)
                }
            } catch (_: Exception) {
            }
        }
        if (pairs.isEmpty()) {
            val first = t.lineSequence().firstOrNull()?.lowercase() ?: ""
            if ("netscape" in first) {
                for (line in t.lineSequence()) {
                    var l = line
                    if (l.startsWith("#HttpOnly_")) l = l.removePrefix("#HttpOnly_")
                    if (l.startsWith("#") || l.isBlank()) continue
                    val f = l.split("\t")
                    if (f.size == 7) pairs += Pair(f[5].trim(), f[6].trim())
                }
            } else {
                t.split("\n").map { it.trim().removeSuffix(";").trim() }
                    .filter { it.isNotBlank() }
                    .forEach { kv -> pairs += if (kv.contains("=")) {
                        val i = kv.indexOf("=")
                        Pair(kv.substringBefore("="), kv.substringAfter("="))
                    } else return "" }
            }
        }
        val out = pairs.joinToString("; ") { "${it.first}=${it.second}" }
            .replace(Regex("[\u0000-\u001f]"), "")
        return out.ifBlank { "" }
    }


    /** 分享口令/链接里的 URL 清洗（去杂质）。 */
    fun tidy(url: String): String {
        var u = url.trimEnd('.', ',', ';', ')')
        Regex("https?://v\\.douyin\\.com/[A-Za-z0-9_-]+/?").find(u)?.let { return it.value }
        Regex("https?://(?:www\\.)?(?:ies)?douyin\\.com/(?:share/)?video/\\d+").find(u)?.let { return it.value }
        return u
    }

    // ---------------- 单视频解析（douyin-parse.py 的移植，带字符串感知的括号配对） ----------------

    fun routerData(html: String): JSONObject? {
        val i = html.indexOf("_ROUTER_DATA")
        if (i < 0) return null
        val seg = html.substring(i)
        val start = seg.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escape = false
        var end = -1
        for (j in start until seg.length) {
            val ch = seg[j]
            if (inString) {
                when {
                    escape -> escape = false
                    ch == '\\' -> escape = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) { end = j + 1; break } }
            }
        }
        if (end < 0) return null
        return try { JSONObject(seg.substring(start, end)) } catch (_: Exception) { null }
    }

    private fun findIn(node: Any?, key: String, out: HashMap<String, Any?>) {
        if (out.containsKey(key)) return
        when (node) {
            is JSONObject -> node.keys().forEach { k ->
                if (out.containsKey(key)) return
                val v = node.opt(k)
                if (k == key && out[k] == null) out[key] = v
                findIn(v, key, out)
            }
            is JSONArray -> for (i in 0 until node.length()) {
                if (out.containsKey(key)) return
                findIn(node.opt(i), key, out)
            }
        }
    }

    private fun douyinTitle(t: String): String {
        var s = t.replace(Regex("[\\x{10000}-\\x{10FFFF}\\u200d\\ufe0f]"), "")
        s = s.replace("|", "｜").replace("?", "？").replace(":", "：").replace("*", "＊")
            .replace("\"", "＂").replace("<", "＜").replace(">", "＞")
            .replace("/", "／").replace("\\", "＼")
        s = s.replace(Regex("[\\x00-\\x1f]"), "")
        s = s.replace(Regex("\\s+"), " ").trim(' ', '.')
        s = s.take(60).trim(' ', '.')
        return s.ifEmpty { "抖音" }
    }

    private fun extractFromRouter(data: JSONObject): Pair<String, String>? {
        val out = HashMap<String, Any?>()
        for (key in listOf("play_addr", "download_addr", "play_addr_lowbr", "desc")) findIn(data, key, out)
        for (key in listOf("play_addr", "download_addr", "play_addr_lowbr")) {
            val pa = out[key] as? JSONObject ?: continue
            val arr = pa.optJSONArray("url_list") ?: continue
            val urls = (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            if (urls.isNotEmpty()) {
                val rawTitle = out["desc"] as? String ?: "douyin_audio"
                return Pair(urls.first(), douyinTitle(rawTitle))
            }
        }
        return null
    }

    /** 单视频：返回 (vid, 媒体地址, 标题)。失败抛 ApiError。必须在 IO 线程调用。 */
    fun parseSingle(url: String): Triple<String, String, String> {
        var vid = Regex("/video/(\\d+)").find(url)?.groupValues?.get(1)
        if (vid == null) {
            val (final, _, _) = fetch(url)
            vid = Regex("\\d{15,21}").find(final)?.value
        }
        if (vid == null) throw ApiError("无法解析视频ID")
        var parsed: Pair<String, String>? = null
        var cover: Pair<String, String>? = null
        for (i in 1..3) {
            val (_, _, body) = fetch("https://www.iesdouyin.com/share/video/$vid/")
            val router = routerData(body)
            parsed = router?.let { extractFromRouter(it) }
            if (parsed != null) { cover = firstCoverUrl(router); break }
            Thread.sleep(2000)
        }
        cover?.let { covers[vid] = it }
        val (mediaUrl, title) = parsed ?: throw ApiError("解析失败（分享页未返回视频数据）。若 Cookie 缺失或过期，请在首页「抖音Cookie」里更新后重试")
        return Triple(vid, mediaUrl, title)
    }

    // ---------------- 合集 / 短剧展开 ----------------

    fun mixId(text: String): String? =
        Regex("/(?:collection|mix/detail|mix)/(\\d{8,})").find(text)?.groupValues?.get(1)
            ?: Regex("[?&]mix_id=(\\d+)").find(text)?.groupValues?.get(1)

    private fun walkAweme(node: Any?, out: MutableList<JSONObject>, info: HashMap<String, String>) {
        when (node) {
            is JSONObject -> {
                if (node.has("aweme_id") && (node.has("desc") || node.has("video"))) {
                    out += node
                    val mi = node.optJSONObject("mix_info")
                    val mixName = mi?.optString("mix_name")
                    if (!mixName.isNullOrBlank() && !info.containsKey("name")) info["name"] = mixName
                }
                node.keys().forEach { k -> walkAweme(node.opt(k), out, info) }
            }
            is JSONArray -> for (i in 0 until node.length()) walkAweme(node.opt(i), out, info)
        }
    }

    /** 解析时顺手记下的封面地址，下载成功后由 DouyinDownloader 取走并落盘。 */
    private val covers = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

    /** 返回 (封面地址, 类型)，video=视频画面，avatar=作者头像兜底 */
    fun takeCover(vid: String): Pair<String, String>? = covers.remove(vid)

    /**
     * 在 _ROUTER_DATA 里找封面地址。
     *
     * 抖音的 cover 不是字符串，而是 {"cover":{"uri":"x","url_list":["http..."]}} 这种对象，
     * 上一版只认 String 值，所以抖音侧的封面永远取不到、通知里一直是占位图。
     * 这里三种形状都吃：纯字符串、url_list/urls 数组、uri + url 模板对象。
     */
    /**
     * 取封面，返回 (地址, 类型)，类型为 "video" 或 "avatar"。
     *
     * v1.6.4 只按字段名粗匹配（cover / video_img / thumb），而抖音分享页里
     * author.avatar_thumb 同样含 thumb，于是取到的其实是**作者头像** ——
     * 用户截图指出的正是这一点。现在按来源分级取最优：
     *   0 = video 节点下的 cover 系字段（真视频画面）
     *   1 = 其它位置的 cover 系字段
     *   2 = 作者头像（只在拿不到画面时按用户要求兜底）
     */
    private fun firstCoverUrl(node: Any?): Pair<String, String>? {
        val found = ArrayList<Pair<Int, String>>()
        coverWalk(node, false, false, 0, found)
        val best = found.minByOrNull { it.first } ?: return null
        return best.second to if (best.first == 2) "avatar" else "video"
    }

    private fun coverWalk(node: Any?, inAuthor: Boolean, inVideo: Boolean, depth: Int,
                          out: MutableList<Pair<Int, String>>) {
        if (depth > 14 || node == null) return
        if (node is JSONObject) {
            for (k in node.keys()) {
                val v = node.opt(k) ?: continue
                val kl = k.lowercase()
                val authorish = inAuthor || kl.contains("author") || kl.contains("user") ||
                        kl.contains("nickname")
                val videoish = inVideo || kl == "video"
                val coverish = kl.contains("cover") || kl.contains("video_img")
                if (authorish && (kl.contains("avatar") || kl.contains("thumb"))) {
                    pickUrl(v)?.let { out += 2 to it }
                } else if (coverish && !authorish) {
                    pickUrl(v)?.let { out += (if (videoish) 0 else 1) to it }
                } else {
                    coverWalk(v, authorish, videoish, depth + 1, out)
                }
            }
        } else if (node is JSONArray) {
            for (i in 0 until minOf(12, node.length())) {
                coverWalk(node.opt(i), inAuthor, inVideo, depth + 1, out)
            }
        }
    }

    private fun pickUrl(v: Any?, depth: Int = 0): String? {
        if (depth > 4 || v == null) return null
        if (v is String) {
            val u = CoverStore.normalize(v)
            return u ?: if (v.startsWith("http")) v else null
        }
        if (v is JSONArray) {
            for (i in 0 until v.length()) {
                val e = v.opt(i)
                if (e is String) CoverStore.normalize(e)?.let { return it }
            }
            return null
        }
        if (v is JSONObject) {
            for (k in listOf("url_list", "urls", "url", "uri")) {
                pickUrl(v.opt(k), depth + 1)?.let { return it }
            }
            // uri + url_template 形式：把占位符换成一个可用的默认尺寸
            val tpl = v.optString("url_list", "")
            if (tpl.isNotBlank()) pickUrl(tpl, depth + 1)?.let { return it }
        }
        return null
    }

    private fun findKey(node: Any?, names: List<String>): Any? {
        when (node) {
            is JSONObject -> {
                for (n in names) if (node.has(n)) return node.opt(n)
                node.keys().forEach { k ->
                    findKey(node.opt(k), names)?.let { return it }
                }
            }
            is JSONArray -> for (i in 0 until minOf(5, node.length())) {
                findKey(node.opt(i), names)?.let { return it }
            }
        }
        return null
    }

    private fun candidateLists(node: Any?, path: String, out: MutableList<Pair<String, List<JSONObject>>>) {
        when (node) {
            is JSONObject -> node.keys().forEach { k -> candidateLists(node.opt(k), "$path/$k", out) }
            is JSONArray -> {
                val dicts = (0 until node.length()).mapNotNull { node.optJSONObject(it) }
                if (dicts.size >= 2) out += Pair(path, dicts)
                for (i in 0 until minOf(3, node.length())) candidateLists(node.opt(i), "$path[]", out)
            }
        }
    }

    private fun idOf(d: JSONObject): String? {
        for (k in listOf("aweme_id", "item_id", "episode_id", "vid", "id")) {
            val v = d.optString(k, "")
            if (Regex("\\d{15,21}").matches(v)) return v
        }
        return null
    }

    private fun episodesFromData(data: Any?, text: String): Pair<Pair<String, List<Episode>>?, List<String>> {
        val cands = mutableListOf<Pair<String, List<JSONObject>>>()
        candidateLists(data, "", cands)
        val scored = mutableListOf<Triple<Int, String, List<JSONObject>>>()
        for ((path, dicts) in cands) {
            val ids = dicts.map { idOf(it) }
            val good = ids.count { it != null }
            if (good >= 2 && good >= 0.8 * dicts.size) {
                val bonus = if (Regex("episode|aweme|item|seq|series|playlet", RegexOption.IGNORE_CASE).containsMatchIn(path)) 1000 else 0
                scored += Triple(bonus + good, path, dicts)
            }
        }
        if (scored.isNotEmpty()) {
            scored.sortByDescending { it.first }
            val dicts = scored[0].third
            val entries = mutableListOf<Episode>()
            val seen = mutableSetOf<String>()
            for ((n, d) in dicts.withIndex()) {
                val vid = idOf(d) ?: continue
                if (vid in seen) continue
                seen += vid
                var name = listOf("title", "desc", "episode_name", "name")
                    .firstOrNull { d.optString(it).isNotBlank() }
                    ?.let { d.optString(it).trim().lineSequence().firstOrNull() ?: "" } ?: ""
                val afterHash = name.split("#").first().trim()
                if (afterHash.isNotBlank()) name = afterHash
                val seq = d.opt("seq") ?: d.opt("episode_no") ?: d.opt("index")
                val display = name.ifBlank { if (seq != null) "第${seq}集" else "第${n + 1}集" }
                entries += Episode("https://www.douyin.com/video/$vid", display.take(50))
            }
            val title = Regex("【(.+?)】").find(text)?.groupValues?.get(1) ?: "抖音合集"
            return Pair(Pair(title, entries), emptyList())
        }
        val diag = mutableListOf<String>()
        diag += if (data is JSONObject) "数据块: " + data.keys().asSequence().take(8).joinToString(",") else "数据是列表"
        for ((path, dicts) in cands.sortedByDescending { it.second.size }.take(5)) {
            val fields = dicts.firstOrNull()?.keys()?.asSequence()?.take(12)?.joinToString(",") ?: ""
            diag += "列表 ${path.takeLast(60)} 共${dicts.size}项，字段: $fields"
        }
        return Pair(null, diag)
    }

    private val CN_DIGITS = mapOf(
        "零" to 0, "〇" to 0, "一" to 1, "二" to 2, "三" to 3, "四" to 4,
        "五" to 5, "六" to 6, "七" to 7, "八" to 8, "九" to 9
    )

    private fun cn2int(sRaw: String): Int? {
        val s = sRaw.trim()
        if (s.isNotEmpty() && s.all { it.isDigit() }) return s.toIntOrNull()
        return try {
            when {
                "百" in s -> {
                    val h = s.substringBefore("百")
                    val rest = s.substringAfter("百")
                    (CN_DIGITS[h] ?: throw IllegalStateException("cn")) * 100 +
                            (if (rest.isEmpty()) 0 else (cn2int(rest) ?: throw IllegalStateException("cn")))
                }
                "十" in s -> {
                    val a = s.substringBefore("十")
                    val b = s.substringAfter("十")
                    (if (a.isEmpty()) 1 else (CN_DIGITS[a] ?: throw IllegalStateException("cn"))) * 10 +
                            (if (b.isEmpty()) 0 else (CN_DIGITS[b] ?: throw IllegalStateException("cn")))
                }
                else -> s.map { CN_DIGITS[it.toString()] ?: throw IllegalStateException("cn") }
                    .joinToString("").toIntOrNull()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun episodeNo(title: String): Int? {
        val m = Regex("第\\s*([零〇一二三四五六七八九十百\\d]+)\\s*[回集章话篇]").find(title) ?: return null
        return cn2int(m.groupValues[1])
    }

    /** 抖音合集默认“最新在前”，按标题里的第N集判断方向并反转成从头到尾。 */
    fun normalizeOrder(entries: List<Episode>): List<Episode> {
        val nums = entries.map { episodeNo(it.name) }.filterNotNull()
        var desc = 0
        var asc = 0
        for (i in 0 until nums.size - 1) {
            when {
                nums[i] > nums[i + 1] -> desc++
                nums[i] < nums[i + 1] -> asc++
            }
        }
        return if (desc > asc) entries.reversed() else entries
    }

    /** 输入 a / 3 / 1-10 / 1,3,5 → 编号列表。 */
    fun parseSelection(text: String, total: Int): List<Int> {
        val t = text.trim().lowercase().replace("，", ",")
        if (t in setOf("a", "all", "全部")) return (1..total).toList()
        val chosen = mutableListOf<Int>()
        for (item in t.ifBlank { "1" }.split(",")) {
            val dash = item.indexOf('-')
            val firstS = if (dash >= 0) item.substring(0, dash).trim() else item.trim()
            val lastS = (if (dash >= 0) item.substring(dash + 1) else "").trim()
            val first = firstS.toIntOrNull() ?: throw ApiError("输入格式不对")
            val last = (lastS.ifEmpty { firstS }).toIntOrNull() ?: throw ApiError("输入格式不对")
            if (!(1 <= first && first <= last && last <= total)) throw ApiError("编号超出范围")
            chosen += (first..last).toList()
        }
        return chosen.distinct()
    }

    // ---------------- 短剧端点发现 ----------------

    private fun joinUrl(base: String, ref: String): String {
        if (ref.startsWith("http")) return ref
        if (ref.startsWith("//")) return "https:$ref"
        if (ref.startsWith("/")) {
            val host = Regex("(https?://[^/]+)").find(base)?.groupValues?.get(1) ?: base
            return host + ref
        }
        return base.substringBeforeLast("/") + "/" + ref
    }

    private fun discoverEndpoints(page: String, base: String): List<String> {
        val srcs = (Regex("<script[^>]+src=\"([^\"]+)\"").findAll(page).map { it.groupValues[1] } +
                Regex("<link[^>]+href=\"([^\"]+\\.js[^\"]*)\"").findAll(page).map { it.groupValues[1] })
            .toList().distinct().take(15)
        val found = HashMap<String, Int>()
        for (s in srcs) {
            val js = plainFetch(joinUrl(base, s))
            for (m in Regex(
                "[\"'](/[A-Za-z0-9_\\-/.]{0,100}(?:playlet|series|mix|collection)[A-Za-z0-9_\\-/.]{0,80})[\"']",
                RegexOption.IGNORE_CASE
            ).findAll(js)) {
                val p = m.groupValues[1]
                if (Regex("\\.(js|css|png|jpe?g|svg|webp)$").containsMatchIn(p) || "share/playlet" in p) continue
                if (Regex("api|aweme|v\\d|webcast", RegexOption.IGNORE_CASE).containsMatchIn(p)) {
                    found[p] = (found[p] ?: 0) + 1
                }
            }
        }
        return found.keys.sortedWith(
            compareByDescending<String> { "playlet" in it.lowercase() }
                .thenByDescending { Regex("detail|list|episode|aweme|item", RegexOption.IGNORE_CASE).containsMatchIn(it) }
                .thenBy { it }
        ).take(12)
    }

    private fun endpointUrl(host: String, path: String, key: String, pid: String, cursor: Long): String {
        val sep = if ("?" in path) "&" else "?"
        return "$host$path${sep}$key=$pid&cursor=$cursor&count=30&aid=6383&device_platform=webapp"
    }

    private fun tryEndpoints(
        paths: List<String>,
        pid: String,
        text: String
    ): Triple<Pair<String, List<Episode>>?, List<String>, HashMap<String, Any?>?> {
        val diag = mutableListOf<String>()
        for (p in paths) {
            val host = if (p.startsWith("/aweme")) "https://www.douyin.com" else "https://www.iesdouyin.com"
            for (key in listOf("playlet_id", "series_id", "object_id")) {
                val (_, st, body) = fetch(endpointUrl(host, p, key, pid, 0))
                val data = try { JSONObject(body) } catch (_: Exception) {
                    diag += "$p?$key: HTTP $st，不是JSON（${body.length}字节）"
                    continue
                }
                val (res, _) = episodesFromData(data, text)
                if (res != null && res.second.isNotEmpty()) {
                    val ctx = HashMap<String, Any?>()
                    ctx["host"] = host
                    ctx["path"] = p
                    ctx["key"] = key
                    ctx["pid"] = pid
                    ctx["data"] = data
                    return Triple(res, diag, ctx)
                }
                val keys = if (data is JSONObject) data.keys().asSequence().take(6).joinToString(",") else "列表"
                diag += "$p?$key: HTTP $st，JSON字段: $keys"
                Thread.sleep(500)
            }
        }
        return Triple(null, diag, null)
    }

    private fun paginate(
        ctx: HashMap<String, Any?>,
        text: String,
        onProgress: (Int) -> Unit
    ): Pair<List<Episode>, Any?> {
        val host = ctx["host"] as String
        val path = ctx["path"] as String
        val key = ctx["key"] as String
        val pid = ctx["pid"] as String
        var data: Any? = ctx["data"]
        val entries = mutableListOf<Episode>()
        val seen = mutableSetOf<String>()
        val total = findKey(data, listOf("total", "total_count", "episode_count", "total_episodes", "series_total"))
        var cursor = 0L
        for (i in 0 until 60) {
            val (res, _) = episodesFromData(data, text)
            val page = res?.second ?: emptyList()
            val new = page.filter { it.url !in seen }
            for (e in new) { seen += e.url; entries += e }
            if (new.isEmpty()) break
            val hasMore = findKey(data, listOf("has_more", "hasMore", "has_next"))
            if (hasMore != null && (hasMore == false || hasMore == 0)) break
            val nxtRaw = findKey(data, listOf("cursor", "next_cursor", "max_cursor"))
            val nxt = when (nxtRaw) {
                is Number -> nxtRaw.toLong()
                is String -> nxtRaw.toLongOrNull()
                else -> null
            }
            cursor = if (nxt != null && nxt != cursor) nxt else entries.size.toLong()
            onProgress(entries.size)
            Thread.sleep(1000)
            val (_, _, body) = fetch(endpointUrl(host, path, key, pid, cursor))
            data = try { JSONObject(body) } catch (_: Exception) { break }
        }
        return Pair(entries, total)
    }

    private fun loadPageJson(page: String): List<Any> {
        val blobs = mutableListOf<Any>()
        fun tryAdd(sRaw: String) {
            val s = sRaw.trim()
            if (s.isEmpty()) return
            val first = s.first()
            if (first != '{' && first != '[') return
            try {
                val obj: Any = if (first == '{') JSONObject(s) else JSONArray(s)
                if (obj.toString().length > 40) blobs += obj
            } catch (_: Exception) {
            }
        }
        for (m in Regex("window\\.([A-Za-z_$][\\w$]*)\\s*=\\s*").findAll(page)) {
            val rest = page.substring(m.range.last + 1)
            val start = rest.indexOfFirst { it == '{' || it == '[' }
            if (start >= 0) tryAdd(rest.substring(start).take(3_000_000))
        }
        for (m in Regex("<script([^>]*)>(.*?)</script>", RegexOption.DOT_MATCHES_ALL).findAll(page)) {
            val attrs = m.groupValues[1]
            val body = m.groupValues[2]
            val idm = Regex("id=\"([^\"]+)\"").find(attrs)?.groupValues?.get(1)
            if (idm != null || attrs.lowercase().contains("json")) {
                tryAdd(body)
                tryAdd(runCatching { java.net.URLDecoder.decode(body, "UTF-8") }.getOrDefault(""))
            }
        }
        for (m in Regex(
            "JSON\\.parse\\(\\s*(?:decodeURIComponent\\(\\s*)?(['\"])(.*?)\\1",
            RegexOption.DOT_MATCHES_ALL
        ).findAll(page)) {
            val s = m.groupValues[2].replace("\\\"", "\"").replace("\\\\", "\\")
            tryAdd(runCatching { java.net.URLDecoder.decode(s, "UTF-8") }.getOrDefault(s))
        }
        return blobs
    }

    private fun playletFromPage(page: String, text: String): Pair<Pair<String, List<Episode>>?, List<String>> {
        val blobs = loadPageJson(page)
        if (blobs.isEmpty()) return Pair(null, listOf("页面里没有找到内嵌的 JSON 数据"))
        val arr = JSONArray()
        blobs.forEach { arr.put(it) }
        return episodesFromData(arr, text)
    }

    /**
     * 抖音合集/短剧 → (名称, 集列表)；普通视频返回 null。
     * 必须在 IO 线程调用。
     */
    fun expand(url: String, text: String): Collection? {
        var finalUrl = url
        if ("v.douyin.com" in url) finalUrl = fetch(url).first
        var mixId = Regex("/(?:collection|mix/detail|mix)/(\\d{8,})").find("$finalUrl $url")?.groupValues?.get(1)
        val isMixText = "合集" in text
        val isPlaylet = "/playlet/" in finalUrl

        if (mixId == null && (isMixText || isPlaylet)) {
            mixId = mixId(finalUrl)
            if (mixId == null) {
                val (f2, st2, page) = fetch(finalUrl)
                mixId = Regex("\"mix_id\"\\s*:\\s*\"?(\\d{8,})")
                    .find(page.replace("&quot;", "\""))?.groupValues?.get(1)
                if (mixId == null) {
                    val (res, diag) = playletFromPage(page, text)
                    if (res != null && res.second.isNotEmpty()) {
                        return Collection(res.first, normalizeOrder(res.second), null)
                    }
                    val paths = discoverEndpoints(page, f2)
                    val pid = Regex("object_id=(\\d{8,})").find(f2)?.groupValues?.get(1)
                        ?: Regex("/detail/(\\d{8,})").find(f2)?.groupValues?.get(1)
                    var diag2: List<String> = emptyList()
                    if (paths.isNotEmpty() && pid != null) {
                        val (res2, d2, ctx) = tryEndpoints(paths, pid, text)
                        diag2 = d2
                        if (res2 != null && ctx != null) {
                            val (entries, total) = paginate(ctx, text) { n ->
                                // 进度静默累加，最终随结果一起提示
                            }
                            val note = if (total is Int && total > entries.size) "注意：合集共 $total 集，只读到 ${entries.size} 个" else null
                            return Collection(res2.first, entries.ifEmpty { res2.second }, note)
                        }
                    }
                    throw ApiError(
                        "没能读出剧集列表（分享页是前端渲染的，HTTP $st2）。\n" +
                                (diag + diag2).take(8).joinToString("\n") +
                                "\n可能需要更新抖音 Cookie，或抖音限制了合集接口。"
                    )
                }
            }
        }
        if (mixId == null) return null

        // 分页接口（旧的无签名接口 → 网页接口）
        val awemes = mutableListOf<JSONObject>()
        val info = HashMap<String, String>()
        val diag = mutableListOf<String>()
        val bases = listOf(
            "https://www.iesdouyin.com/web/api/mix/item/list/?device_platform=webapp&aid=6383&mix_id={m}&count=20&cursor={c}",
            "https://www.douyin.com/aweme/v1/web/mix/aweme/?device_platform=webapp&aid=6383&channel=channel_pc_web&mix_id={m}&count=20&cursor={c}"
        )
        for (base in bases) {
            var cursor = 0
            val got = mutableListOf<JSONObject>()
            for (i in 0 until 60) {
                val (_, st, body) = fetch(base.replace("{m}", mixId).replace("{c}", cursor.toString()))
                val data = try { JSONObject(body) } catch (_: Exception) {
                    diag += "${base.split("/")[2]}: HTTP $st，返回的不是数据（${body.length} 字节）"
                    break
                }
                val before = got.size
                walkAweme(data.optJSONArray("aweme_list") ?: data, got, info)
                if (!(data.optBoolean("has_more", false)) || got.size == before) break
                cursor = (data.opt("cursor") as? Number)?.toInt() ?: got.size
                Thread.sleep(1000)
            }
            if (got.isNotEmpty()) { awemes += got; break }
            if (diag.isEmpty() || !diag.last().startsWith(base.split("/")[2])) {
                diag += "${base.split("/")[2]}: 没有视频数据"
            }
        }
        if (awemes.isEmpty()) {
            val (_, st3, body3) = fetch("https://www.iesdouyin.com/share/mix/detail/$mixId/")
            routerData(body3)?.let { walkAweme(it, awemes, info) }
            if (awemes.isEmpty()) diag += "分享页: HTTP $st3，页面内没有视频列表（${body3.length} 字节）"
        }
        if (awemes.isEmpty()) {
            throw ApiError(
                "读取合集失败：\n" + diag.joinToString("\n") +
                        "\n可能需要更新抖音 Cookie（首页「抖音Cookie」设置），或抖音限制了合集接口。\n" +
                        "临时办法：在抖音里逐个复制视频分享链接，一起粘贴到本App批量下载。"
            )
        }
        val seen = mutableSetOf<String>()
        val entries = mutableListOf<Episode>()
        for (a in awemes) {
            val aid = a.optString("aweme_id")
            if (aid.isBlank() || aid in seen) continue
            seen += aid
            val descFirst = a.optString("desc").trim().lineSequence().firstOrNull()?.takeIf { it.isNotBlank() } ?: aid
            entries += Episode("https://www.douyin.com/video/$aid", descFirst.take(50))
        }
        return Collection(info["name"] ?: "抖音合集${mixId.takeLast(6)}", normalizeOrder(entries), null)
    }
}
