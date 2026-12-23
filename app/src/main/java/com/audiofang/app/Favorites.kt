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

    private fun load(): MutableList<Col> {
        val out = mutableListOf<Col>()
        val raw = Prefs.favJson
        if (raw.isNotBlank()) {
            runCatching {
                val arr = JSONObject(raw).optJSONArray("cols") ?: return@runCatching
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val n = o.optString("n")
                    if (n.isBlank()) continue
                    val set = LinkedHashSet<Long>()
                    o.optJSONArray("ids")?.let { ia ->
                        for (k in 0 until ia.length()) {
                            val v = ia.optLong(-1)
                            if (v > 0) set += v
                        }
                    }
                    out += Col(n, set)
                }
            }
        }
        if (out.none { it.name == DEFAULT }) out.add(0, Col(DEFAULT, LinkedHashSet()))
        return out
    }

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

    /** 已收藏但在当前库里已不存在的 id，供上层清理。 */
    fun prune(aliveIds: Set<Long>) {
        val cols = load()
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
