package com.audiofang.app

import android.content.Context

/**
 * 三平台状态文案的唯一来源。
 *
 * v1.5.2 起状态不再堆在首页，而是拆进「登录 / Cookie 设置」二级页的每一栏，
 * 由各自的「检测」按钮单独刷新。这里只做搬运，判定逻辑与 1.5.1 保持一致：
 * B站看 Prefs.sessdata + BiliApi 在线校验，YouTube 走 YoutubeClient.checkCookie()，
 * 抖音看 Prefs.dyCookie 里有没有 sessionid 字段。
 *
 * 注意：三个函数都可能触发网络请求，必须在 IO 线程调用。
 */
object StatusText {

    fun bili(): String {
        val sd = Prefs.sessdata
        if (sd.isBlank()) {
            return "B站：未登录（只能下 64/132/192K 档 AAC，点「登录」解锁 Hi-Res）"
        }
        return when (BiliApi.isLoggedIn()) {
            true -> {
                val left = BiliApi.daysLeft(sd)
                if (left != null && left < 7) "B站：登录有效（约 ${left.toInt().coerceAtLeast(0)} 天内到期，建议重扫）"
                else "B站：登录有效"
            }
            false -> "B站：登录已过期，请点「登录」重新扫码"
            null -> "B站：暂时无法确认，按当前凭证继续"
        }
    }

    fun youtube(ctx: Context): String = when (YoutubeClient.checkCookie()) {
        YoutubeClient.CookieState.MISSING -> "YouTube：未配置 Cookie（不配也能用，但易被验证拦截）"
        YoutubeClient.CookieState.VALID ->
            "YouTube：Cookie 有效｜引擎 " + YoutubeClient.engineVersion(ctx) +
                    if (YoutubeClient.isEngineStale(ctx)) "（偏旧，点本栏「检测」会自动更新引擎）" else ""
        YoutubeClient.CookieState.INVALID -> "YouTube：Cookie 已失效，请点「Cookie」重新粘贴"
        YoutubeClient.CookieState.UNKNOWN -> "YouTube：Cookie 已配置（网络原因无法确认，按现状继续）"
    }

    /**
     * 抖音状态。v1.7.0 起抖音只通过粘贴/导入 Cookie 配置（不再有网页扫码入口），
     * 凭证仍然存进 Prefs.dyCookie，所以判定口径不变。
     */
    fun douyin(): String {
        val dy = Prefs.dyCookie
        return when {
            dy.isBlank() -> "抖音：未登录（单视频可用，合集常需要登录态）"
            Regex("(^|;)\\s*sessionid=").containsMatchIn(dy) -> "抖音：已登录（Cookie 含 sessionid）"
            else -> "抖音：Cookie 已配置（未含登录字段，合集可能受限）"
        }
    }
}
