#!/usr/bin/env python3
"""回归测试：播放与应用内更新相关的清单/依赖声明是否齐全。

跑法：python3 tools/test_player_manifest.py   （仅标准库，无第三方依赖）

这里守的全是「编译能过、装得上、一点就崩或静默空白」这一类问题。
v1.5.3 就栽在 AudioPlayerService 少了 MediaSessionService 的 intent-filter：
Media3 的 SessionToken 用 queryIntentServices 按 action 找服务，找不到就同步抛
IllegalArgumentException，表现是点播放闪退。所以把它钉成测试。
"""
import io
import os
import re
import sys
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
AND = "{http://schemas.android.com/apk/res/android}"
FAILURES = []
TOTAL = 0

SRC = os.path.join(ROOT, "app", "src", "main")


def check(name, cond, detail=""):
    global TOTAL
    TOTAL += 1
    print(("  ok - " if cond else "  FAIL - ") + name + ("" if cond else " :: " + str(detail)[:200]))
    if not cond:
        FAILURES.append((name, detail))


def read(p):
    return io.open(p, encoding="utf-8").read()


def main():
    man = ET.parse(os.path.join(SRC, "AndroidManifest.xml")).getroot()
    app = man.find("application")

    # 元素名不带命名空间，属性才带 —— 上一版这里写错导致全部查空
    services = list(app.iter("service"))
    providers = list(app.iter("provider"))
    perms = {e.get(AND + "name") for e in man.iter("uses-permission")}

    # 1) 播放服务：声明 + 类型 + Media3 必需的 action
    svc = next((s for s in services
                if (s.get(AND + "name") or "").endswith(".AudioPlayerService")), None)
    check("AudioPlayerService declared", svc is not None, "清单里没有 AudioPlayerService")
    if svc is not None:
        check("service foregroundServiceType=mediaPlayback",
              (svc.get(AND + "foregroundServiceType") or "") == "mediaPlayback",
              svc.get(AND + "foregroundServiceType"))
        actions = [a.get(AND + "name")
                   for f in svc.findall("intent-filter") for a in f.findall("action")]
        check("service declares MediaSessionService intent-filter",
              "androidx.media3.session.MediaSessionService" in actions,
              "缺这个 action 时 SessionToken 同步抛异常，点播放即闪退；实际 actions=%s" % actions)

    # 2) 权限齐全
    check("FOREGROUND_SERVICE_MEDIA_PLAYBACK permission",
          "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK" in perms, sorted(perms))
    check("REQUEST_INSTALL_PACKAGES permission",
          "android.permission.REQUEST_INSTALL_PACKAGES" in perms, sorted(perms))

    # 3) FileProvider 的 authority 必须与代码拼出的字符串一致，否则 getUriForFile 抛异常
    upd = read(os.path.join(SRC, "java", "com", "audiofang", "app", "UpdateManager.kt"))
    m = re.search(r'packageName\s*\+\s*"\.([A-Za-z]+)"', upd)
    suffix = m.group(1) if m else None
    check("code builds FileProvider authority", suffix is not None, "没在 UpdateManager 里找到 authority 拼接")
    fp = next((p for p in providers if (p.get(AND + "name") or "").endswith("FileProvider")), None)
    check("FileProvider declared", fp is not None, "清单里没有 FileProvider")
    if fp is not None and suffix:
        pkg = man.get("package") or "com.audiofang.app"
        want, got = pkg + "." + suffix, fp.get(AND + "authorities")
        check("FileProvider authority matches code", got == want, "code=%s manifest=%s" % (want, got))
        meta = fp.find("meta-data")
        res = meta.get(AND + "resource") if meta is not None else None
        check("FileProvider paths resource set", res == "@xml/file_paths", res)

    # 4) file_paths.xml 只暴露 cache 下的 update/，不开放外部存储
    fp_xml = os.path.join(SRC, "res", "xml", "file_paths.xml")
    check("file_paths.xml exists", os.path.exists(fp_xml), fp_xml)
    if os.path.exists(fp_xml):
        paths = ET.parse(fp_xml).getroot()
        cache = [e for e in paths if e.tag == "cache-path"]
        check("cache-path update/ declared",
              any((e.get("path") or "").rstrip("/") == "update" for e in cache),
              [(e.get("path") or "") for e in cache])
        check("no external-storage path exposed",
              not any(e.tag in ("external-path", "external-files-path",
                                "external-cache-path") for e in paths),
              [e.tag for e in paths])

    # 5) media3 必须锁在 minCompileSdk=34 的那条线上（1.5.x 起要 compileSdk 35）
    g = read(os.path.join(ROOT, "app", "build.gradle.kts"))
    vers = set(re.findall(r"androidx\.media3:media3-[a-z-]+:([0-9.]+)", g))
    check("media3 pinned to 1.4.x", bool(vers) and all(v.startswith("1.4.") for v in vers), sorted(vers))
    cs = re.search(r"compileSdk = (\d+)", g)
    check("compileSdk stays 34", cs is not None and cs.group(1) == "34",
          cs.group(1) if cs else None)
    check("useLegacyPackaging kept", "useLegacyPackaging = true" in g, "第五节第 1 条，yt-dlp 引擎的命门")

    # 6) 播放页两个静默失效点
    pp = read(os.path.join(SRC, "java", "com", "audiofang", "app", "PlayerPage.kt"))
    check("RecyclerView has LayoutManager", "layoutManager =" in pp,
          "不设 LayoutManager 的列表是静默空白")
    check("uses setMediaItems, not setMediaList",
          "setMediaItems(" in pp and "setMediaList(" not in pp,
          "Media3 1.x 已改名 setMediaItems")
    check("SessionToken construction guarded",
          re.search(r"try\s*\{[\s\S]{0,200}SessionToken\(", pp) is not None,
          "SessionToken 解析失败是同步抛的，不包起来就是一次闪退")

    # ---- v1.5.6 新增断言 ----
    check("SoundActivity registered",
          any((s0.get(AND + "name") or "").endswith(".SoundActivity")
              for s0 in app.iter("activity")), "音效设置页没注册，startActivity 会 ActivityNotFound")

    dr = os.path.join(SRC, "res", "drawable")
    for need in ("ic_star.xml", "ic_tab_home.xml", "ic_delete.xml"):
        check("drawable/%s exists" % need, os.path.exists(os.path.join(dr, need)), need)

    pp = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "PlayerPage.kt"),
                 encoding="utf-8").read()
    lay = io.open(os.path.join(SRC, "res", "layout", "page_player.xml"), encoding="utf-8").read()
    check("filter chips fill row with weights",
          "ViewGroup.LayoutParams.WRAP_CONTENT, 1f)" in pp.replace(
              "LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)",
              "ViewGroup.LayoutParams.WRAP_CONTENT, 1f)") or "WRAP_CONTENT, 1f)" in pp,
          "标签未用 weight 均分，不会铺满整行")
    check("filterRow is not inside HorizontalScrollView",
          "filterRow" in lay and lay.index("filterRow") < lay.find("collectionScroll"),
          "筛选行还在滚动容器里，无法均分铺满")
    check("delete icon in fixed right column", "(40 * d).toInt()" in pp, "删除图标没有固定列宽")
    check("favorites persisted in Prefs",
          "favJson" in io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "Prefs.kt"),
                               encoding="utf-8").read(), "收藏没有持久化字段")

    fx = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioFx.kt"),
                 encoding="utf-8").read()
    # BassBoost/Virtualizer 的 setter 是 setStrength，getter 才叫 getRoundedStrength，
    # 名字不对称，Kotlin 合成不出属性（实测编译报 Unresolved reference）
    check("audiofx uses setStrength()", "setStrength(" in fx and "bassBoostRoundedStrength =" not in fx,
          "用了不存在的属性名，编不过")
    check("fx attached to player session",
          "player.audioSessionId" in io.open(
              os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
              encoding="utf-8").read(),
          "音效没挂到播放器的 audioSessionId，改了不会有效果")

    svc = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
                  encoding="utf-8").read()
    check("session has custom BitmapLoader", "setBitmapLoader(" in svc,
          "本地封面 file:// 需要自定义 loader，否则通知栏大图标取不到")

    # ---- v1.5.7 断言 ----
    pp2 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "PlayerPage.kt"),
                  encoding="utf-8").read()
    check("row root has MATCH_PARENT LayoutParams",
          re.search(r"RecyclerView\.LayoutParams\(\s*ViewGroup\.LayoutParams\.MATCH_PARENT", pp2) is not None,
          "条目根视图没设宽度，删除图标会跟随文字而非固定右列")
    check("title shows full name", "maxLines = 6" in pp2 and "TruncateAt" not in pp2,
          "标题仍被单行省略，名称显示不完整")
    check("filter label is 本地 not 提取", 'EXTRACT to "本地"' in pp2, "筛选标签未改成「本地」")
    check("AudioLibrary label 本地",
          'EXTRACT -> "本地"' in io.open(os.path.join(SRC, "java", "com", "audiofang", "app",
                                                       "AudioLibrary.kt"), encoding="utf-8").read(),
          "platformLabel 未同步改成「本地」")

    svc2 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
                   encoding="utf-8").read()
    check("custom MediaNotification.Provider installed",
          "setMediaNotificationProvider(" in svc2,
          "仍用 Media3 默认通知，OriginOS 上不画封面与进度")
    check("notification ticker present", "postDelayed" in svc2 or "Notifier" in svc2,
          "没有每秒刷新通知进度的循环")
    check("notif layout exists",
          os.path.exists(os.path.join(SRC, "res", "layout", "notif_audio.xml")),
          "自定义通知布局缺失")
    notif = (os.path.join(SRC, "res", "layout", "notif_audio.xml"))
    if os.path.exists(notif):
        nx = io.open(notif, encoding="utf-8").read()
        check("notif has ProgressBar", "ProgressBar" in nx, "通知里没有进度条控件")
        # v1.5.8 起封面走系统媒体模板的 largeIcon，自绘布局刻意不放 ImageView，
    # 否则与系统模板叠加，出现上一版那种两套按钮/两行标题的重复
    check("artwork delivered by largeIcon",
          "setLargeIcon" in io.open(os.path.join(SRC, "java", "com", "audiofang", "app",
                                                 "AudioNotifier.kt"), encoding="utf-8").read(),
          "封面必须走 largeIcon，否则系统媒体卡片不画封面")
    check("notif layout avoids duplicated controls", "ImageView" not in nx,
          "自绘布局里不该再放封面控件，会与系统模板叠加")

    # ---- v1.5.8 断言：频段单位、多段引擎、通知点按跳转、封面链路 ----
    fx = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioFx.kt"),
                 encoding="utf-8").read()
    check("band freq converted from mHz", "/ 1000f" in fx,
          "getBandFreqRange 返回毫赫，不换算会导致频率标注与预设插值全部错位")
    check("DynamicsProcessing multi-band path",
          "VARIANT_FAVOR" in fx and "DP_FREQS" in fx,
          "没走 DP 多段均衡，频段数仍受厂商 Equalizer 限制")
    check("reverb spatial effect present",
          "EnvironmentalReverb" in fx and "setReverbLevel" in fx,
          "空间感只靠 Virtualizer，多数设备听不出来")

    nx = io.open(os.path.join(SRC, "res", "layout", "notif_audio.xml"), encoding="utf-8").read()
    check("notif has 12 seek zones", all(("notifZ%d" % i) in nx for i in range(12)),
          "通知进度条缺少分区点击，无法在通知上定位进度")
    check("notif keeps ProgressBar", "ProgressBar" in nx, "通知缺少进度条本体")

    pp3 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
                  encoding="utf-8").read()
    check("service handles seek zones", "ACTION_SEEK" in pp3 and "getIntExtra" in pp3,
          "服务没处理通知上的分区跳转")
    check("seek broadcast registered", "addAction(AudioNotifier.ACTION_SEEK)" in pp3,
          "ACTION_SEEK 没进 IntentFilter，点击区不会回调")

    cs = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "CoverStore.kt"),
                 encoding="utf-8").read()
    check("per-host referer for covers", "hdslb" in cs and "ixigua" in cs,
          "图床防盗链需按域名给 Referer，写死 B站会让抖音封面取不到")
    check("protocol-relative url normalized", 'startsWith("//")' in cs,
          "B站 pic 常以 // 开头，不补 https: 就是非法地址")
    check("cover diagnostics recorded",
          "coverMap" in io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "Prefs.kt"),
                                encoding="utf-8").read(),
          "没有封面诊断存储，失败时定位不了环节")

    dy = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "DouyinApi.kt"),
                 encoding="utf-8").read()
    check("douyin cover handles url_list", "url_list" in dy,
          "抖音 cover 是对象里的 url_list 数组，只认字符串永远取不到")

    yt = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "YoutubeClient.kt"),
                 encoding="utf-8").read()
    check("youtube thumbnail fallback by id", "i.ytimg.com/vi/" in yt,
          "元数据缺 thumbnail 时没有兜底地址")

    an = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioNotifier.kt"),
                 encoding="utf-8").read()
    check("no unverified notification APIs",
          all(x not in an for x in ("setCustomContentHeight", "FLAG_INCREMENTAL",
                                    "FLAG_MUTABLE_COMPAT")),
          "用了 android.jar 里不存在的成员，会编译失败")
    check("largeIcon kept for artwork", "setLargeIcon" in an,
          "系统媒体模板靠 largeIcon 画封面，去掉就没封面")

    print("PASS: %d" % (TOTAL - len(FAILURES)))
    print("FAIL: %d" % len(FAILURES))
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())
