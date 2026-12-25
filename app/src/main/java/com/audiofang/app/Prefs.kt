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

    /**
     * 动态处理组合：关闭 / 人声 / 器乐 / 低噪 / 夜间 / 近讲ASMR。
     * 与 EQ 档位互相独立——换组合不会动你调过的频段增益，反之亦然。
     */
    var soundStyle: String
        get() = if (::sp.isInitialized) sp.getString("soundStyle", "关闭") ?: "关闭" else "关闭"
        set(v) { sp.edit().putString("soundStyle", v).apply() }

    /**
     * 播放顺序，直接存 media3 的 Player.REPEAT_MODE_* 原值
     * （实测 0=OFF、1=ONE、2=ALL，别自己编号）。
     * 存盘、界面、播放器共用同一套值，不做映射，少一层转换就少一处写错的机会。
     */
    var repeatMode: Int
        get() = if (::sp.isInitialized) sp.getInt("repeatMode", PlayMode.default()) else PlayMode.default()
        set(v) { sp.edit().putInt("repeatMode", v).apply() }

    /**
     * 播放顺序（含随机）的单一真相：0 顺序 / 1 列表循环 / 2 单曲循环 / 3 随机。
     * 不分别存 repeatMode 与 shuffle 两个键——它们会各自漂移（比如线控只改了 shuffle），
     * 存一个顺序值再由 PlayMode 派生两个维度才不会不一致。-1 表示尚未写入，需迁移。
     */
    var playOrder: Int
        get() = if (::sp.isInitialized) sp.getInt("playOrder", -1) else -1
        set(v) { sp.edit().putInt("playOrder", v).apply() }

    /** 定时关闭的设定：0=关，-1=播完当前，其余为分钟数。剩余时间靠 endAt 计算。 */
    var sleepMinutes: Int
        get() = if (::sp.isInitialized) sp.getInt("sleepMinutes", 0) else 0
        set(v) { sp.edit().putInt("sleepMinutes", v).apply() }

    var soundCustom: String
        get() = if (::sp.isInitialized) sp.getString("soundCustom", "") ?: "" else ""
        set(v) { sp.edit().putString("soundCustom", v).apply() }

    var dyCookie: String
        get() = if (::sp.isInitialized) sp.getString("dyCookie", "") ?: "" else ""
        set(v) { sp.edit().putString("dyCookie", v).apply() }

    var ytCookie: String
        get() = if (::sp.isInitialized) sp.getString("ytCookie", "") ?: "" else ""
        set(v) { sp.edit().putString("ytCookie", v).apply() }

    /**
     * 交叉馈送强度 0..1000（对应馈入比例 0..45%）。
     * 与 EQ 档位、处理组合彼此独立，单独存一项，改它不影响另外两个。
     */
    var crossfeed: Int
        get() = if (::sp.isInitialized) sp.getInt("crossfeed", 0) else 0
        set(v) { sp.edit().putInt("crossfeed", v).apply() }

    /** 立体声宽度（%）：50~140，100=原样。上限刻意不给更高，过度展宽会让人声中心发空 */
    var crossfeedWidth: Int
        get() = if (::sp.isInitialized) sp.getInt("crossfeedWidth", 100) else 100
        set(v) { sp.edit().putInt("crossfeedWidth", v).apply() }

    /** 左右平衡：-100~+100，0=居中；正数声像偏右（左声道衰减），负数反之 */
    var crossfeedBalance: Int
        get() = if (::sp.isInitialized) sp.getInt("crossfeedBalance", 0) else 0
        set(v) { sp.edit().putInt("crossfeedBalance", v).apply() }

    /** 高通截止频率 Hz，0=关闭 */
    var crossfeedHpf: Int
        get() = if (::sp.isInitialized) sp.getInt("crossfeedHpf", 0) else 0
        set(v) { sp.edit().putInt("crossfeedHpf", v).apply() }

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
