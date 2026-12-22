package com.audiofang.app

import android.app.Application

/**
 * 启动时先把 Prefs 和夜间模式定好。
 *
 * 必须在任何 Activity 起来之前调 setDefaultNightMode，否则会先渲染一帧浅色背景再翻黑，
 * 深色模式下每次冷启动都白闪一下。AndroidManifest 里的 android:name 指向本类。
 */
class AudioFangApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        UiTheme.applyToApp()
    }
}
