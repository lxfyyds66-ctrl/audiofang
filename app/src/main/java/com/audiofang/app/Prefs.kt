package com.audiofang.app

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        if (!::sp.isInitialized) {
            sp = ctx.applicationContext.getSharedPreferences("audiofang", Context.MODE_PRIVATE)
        }
    }

    var sessdata: String
        get() = if (::sp.isInitialized) sp.getString("sessdata", "") ?: "" else ""
        set(v) { sp.edit().putString("sessdata", v).apply() }

    var buvid: String
        get() = if (::sp.isInitialized) sp.getString("buvid", "") ?: "" else ""
        set(v) { sp.edit().putString("buvid", v).apply() }

    var dyCookie: String
        get() = if (::sp.isInitialized) sp.getString("dyCookie", "") ?: "" else ""
        set(v) { sp.edit().putString("dyCookie", v).apply() }

    var ytCookie: String
        get() = if (::sp.isInitialized) sp.getString("ytCookie", "") ?: "" else ""
        set(v) { sp.edit().putString("ytCookie", v).apply() }

    private const val doneKey = "doneKeys"

    /** 该条目此前是否已成功下载过（按平台:ID 记录，与文件名无关）。 */
    fun isDone(key: String): Boolean {
        if (!::sp.isInitialized) return false
        return sp.getStringSet(doneKey, emptySet())?.contains(key) == true
    }

    fun markDone(key: String) {
        if (!::sp.isInitialized) return
        val cur = HashSet(sp.getStringSet(doneKey, emptySet()) ?: emptySet())
        if (cur.add(key)) sp.edit().putStringSet(doneKey, cur).apply()
    }

    fun clearDoneKeys() {
        if (::sp.isInitialized) sp.edit().remove(doneKey).apply()
    }
}
