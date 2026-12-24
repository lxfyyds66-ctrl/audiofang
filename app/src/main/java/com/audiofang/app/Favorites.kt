package com.audiofang.app

import org.json.JSONArray
import org.json.JSONObject

/**
 * 收藏夹：一个媒体文件可以同时属于多个自定义收藏夹。
 *
 * 键用 MediaStore 的 _id。要清楚的代价：删掉文件再重新转换会得到新的 _id，
 * 收藏关系不会自动跟过去——因为文件名不含 ID（第五节第 6 条），
 * 没有别的稳定标识可用。收藏集合在渲染时会与现存文件求交集，
 * 所以失效项只是不再出现，不会报错。
 */
object Favorites {
    const val DEFAULT = "默认收藏"

    private class Col(var name: String, val ids: MutableSet<Long>)

    /**
     * 返回 (集合, 是否可信)。
     * trusted=false 表示 favJson 有内容却没解析出收藏夹（格式损坏或历史 bug 写入的脏数据）。
     * 此时只读不写——否则一次 prune 就把用户所有收藏清空。
     */
    private fun loadTrusted(): Pair<MutableList<Col>, Boolean> {
        val out = mutableListOf<Col>()
        val raw = Prefs.favJson
        var trusted = true
        if (raw.isNotBlank()) {
            runCatching {
                val arr = JSONObject(raw).optJSONArray("cols") ?: JSONArray()
                if (arr.length() == 0) trusted = false
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val n = o.optString("n")
                    if (n.isBlank()) continue
                    val set = LinkedHashSet<Long>()
                    o.optJSONArray("ids")?.let { ia ->
                        for (k in 0 until ia.length()) {
                            // 必须是 optLong(下标, 默认值)。上一版写成 optLong(-1)，
                            // 那个 -1 被当成数组下标：越界只会返回 0，于是 v>0 恒不成立，
                            // 收藏写得进、永远读不出；再叠加 prune 把清空结果写回磁盘，
                            // 表现就是「点了收藏，收藏栏一直空白」。
                            val v = ia.optLong(k, -1L)
                            if (v > 0) set += v
                        }
                    }
                    out += Col(n, set)
                }
            }.onFailure { trusted = false }
        }
        if (out.none { it.name == DEFAULT }) out.add(0, Col(DEFAULT, LinkedHashSet()))
        return Pair(out, trusted)
    }

    private fun load(): MutableList<Col> = loadTrusted().first

    private fun save(cols: List<Col>) {
        val arr = JSONArray()
        cols.forEach { c ->
            val o = JSONObject()
            o.put("n", c.name)
            o.put("ids", JSONArray(c.ids.toList()))
            arr.put(o)
        }
        Prefs.favJson = JSONObject().put("cols", arr).toString()
    }

    fun names(): List<String> = load().filter { it.ids.isNotEmpty() || it.name == DEFAULT }.map { it.name }

    fun allNames(): List<String> = load().map { it.name }

    fun idsIn(col: String?): Set<Long> {
        val cols = load()
        return if (col == null) cols.flatMap { it.ids }.toSet()
        else cols.firstOrNull { it.name == col }?.ids?.toSet() ?: emptySet()
    }

    fun contains(id: Long): Boolean = load().any { id in it.ids }

    fun belonging(id: Long): List<String> = load().filter { id in it.ids }.map { it.name }

    /**
     * 已收藏但在当前库里已不存在的 id，供上层清理。
     *
     * 两道保险：空集直接跳过（MediaStore 查询失败会给出空列表，那不是"文件都没了"）；
     * 解析不可信时也跳过。否则清理逻辑会把"读不出来"当成"文件不存在"，静默清空收藏。
     */
    fun prune(aliveIds: Set<Long>) {
        if (aliveIds.isEmpty()) return
        val (cols, trusted) = loadTrusted()
        if (!trusted) return
        var changed = false
        cols.forEach { if (it.ids.removeAll(it.ids.filterNot { x -> x in aliveIds }.toSet())) changed = true }
        if (changed) save(cols)
    }

    fun toggle(col: String, id: Long): Boolean {
        val cols = load()
        val c = cols.firstOrNull { it.name == col } ?: Col(col, LinkedHashSet()).also { cols += it }
        val added: Boolean
        if (id in c.ids) { c.ids -= id; added = false } else { c.ids += id; added = true }
        save(cols)
        return added
    }

    fun removeFromAll(id: Long) {
        val cols = load()
        if (cols.any { id in it.ids }) {
            cols.forEach { it.ids -= id }
            save(cols)
        }
    }

    fun create(name: String): Boolean {
        val t = name.trim()
        if (t.isBlank() || t.length > 24) return false
        val cols = load()
        if (cols.any { it.name == t }) return false
        cols += Col(t, LinkedHashSet())
        save(cols)
        return true
    }

    fun rename(old: String, neu: String): Boolean {
        val t = neu.trim()
        if (old == DEFAULT || t.isBlank() || t.length > 24) return false
        val cols = load()
        if (cols.any { it.name == t }) return false
        val c = cols.firstOrNull { it.name == old } ?: return false
        c.name = t
        save(cols)
        return true
    }

    fun drop(name: String) {
        if (name == DEFAULT) return
        val cols = load().filter { it.name != name }
        save(cols)
    }
}
