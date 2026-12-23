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
        // 背景在 Activity 创建时就贴到 android.R.id.content 上，
        // 这样四个页面一处都不用改；布局根节点没有自己的背景，能透出来。
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {
                BlurBackdrop.attach(a)
            }

            override fun onActivityStarted(a: android.app.Activity) = Unit
            override fun onActivityResumed(a: android.app.Activity) = Unit
            override fun onActivityPaused(a: android.app.Activity) = Unit
            override fun onActivityStopped(a: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) = Unit
            override fun onActivityDestroyed(a: android.app.Activity) = Unit
        })
    }
}
