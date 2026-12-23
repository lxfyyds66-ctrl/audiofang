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

    /**
     * 深色模式档位：0 跟随系统 / 1 强制浅色 / 2 强制深色（常量见 UiTheme）。
     * 只是界面偏好，与 Cookie、已下载记录互不影响，切档不会丢任何数据。
     */
    var themeMode: Int
        get() = if (::sp.isInitialized) sp.getInt("themeMode", 0) else 0
        set(v) { sp.edit().putInt("themeMode", v).apply() }

    /** 收藏数据：JSON 字符串，形如 {"cols":[{"n":"通勤","ids":[12,31]}]}。 */
    var favJson: String
        get() = if (::sp.isInitialized) sp.getString("favJson", "") ?: "" else ""
        set(v) { sp.edit().putString("favJson", v).apply() }

    /** 音效：当前生效的档位名 + 已保存的自定义档位 JSON 列表。 */
    var soundActive: String
        get() = if (::sp.isInitialized) sp.getString("soundActive", "原声") ?: "原声" else "原声"
        set(v) { sp.edit().putString("soundActive", v).apply() }

    /** 封面诊断表：键 -> 规范化后的地址（空串表示源没给字段），供「检测」显示。 */
    var coverMap: String
        get() = if (::sp.isInitialized) sp.getString("coverMap", "") ?: "" else ""
        set(v) { sp.edit().putString("coverMap", v).apply() }

    var soundCustom: String
        get() = if (::sp.isInitialized) sp.getString("soundCustom", "") ?: "" else ""
        set(v) { sp.edit().putString("soundCustom", v).apply() }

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
