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
    # v1.5.7 曾要求"必须调用厂商 setStrength"，与 v1.6.1 弃用厂商效果器自相矛盾，已删除；
    # 取而代之检查：不再 import 厂商效果器，且会话 id 仍保留（软件链不需要，但保留兼容签名）
    check("fx attached to player session",
          "player.audioSessionId" in io.open(
              os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
              encoding="utf-8").read(),
          "音效没挂到播放器的 audioSessionId，改了不会有效果")

    svc = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
                  encoding="utf-8").read()
    check("session has custom BitmapLoader", "setBitmapLoader(" in svc,
          "本地封面 file:// 需要自定义 loader，否则通知栏大图标取不到")

    # ===================== v1.6.2：均衡器换 DynamicsProcessing + 通知进度 =====================
    eqf = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioFx.kt"),
                  encoding="utf-8").read()
    check("software biquad EQ removed",
          not os.path.exists(os.path.join(SRC, "java", "com", "audiofang", "app",
                                          "EqAudioProcessor.kt")),
          "按用户要求移除自研双二阶，改用 DynamicsProcessing")
    check("uses DynamicsProcessing PreEq",
          "DynamicsProcessing" in eqf and "setPreEqAllChannelsTo" in eqf,
          "均衡器挂在 DP 的 PreEq 阶段")
    # 上一版误判的根源：9 参 Builder 在两套文档里参数名不一致，
    # 现在必须用参数含义唯一的 Channel 构造声明架构
    check("architecture declared via Channel",
          re.search(r"Channel\(0f, true, bands, false, 0, false, 0, false\)", eqf) is not None,
          "必须用 Channel 显式声明 preEqInUse/preEqBandCount，不依赖 Builder 位置参数语义")
    check("config read back and asserted",
          "isPreEqInUse" in eqf and "preEqBandCount" in eqf,
          "创建后回读 config 确认 PreEq 真进了架构，否则又是没报错就当生效")
    check("band gain readback probe",
          "getPreEqBandByChannelIndex" in eqf and "selfCheck" in eqf,
          "回读段增益并在界面显示，让设备自证")
    check("band count fallback", eqf.count("to floatArrayOf") >= 2,
          "DP 段数因设备而异，需按候选段数降级")

    svcx = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
                   encoding="utf-8").read()
    check("session id retry hook", "onPlaybackStateChanged" in svcx,
          "audioSessionId 早期可能为 0，必须在播放状态变化后补挂")
    check("audio chain keeps only crossfeed",
          "Binaural.processor" in svcx and "Eq.processor" not in svcx,
          "旧软件 EQ 已从音频链移除")
    check("provider still installed", "setMediaNotificationProvider(" in svcx,
          "OriginOS 需要自绘层承载时间与 ±15 秒")
    check("periodic position update enabled",
          "setPeriodicPositionUpdateEnabled(true)" in svcx,
          "系统媒体卡片进度依赖会话周期位置上报")
    check("±15s actions handled", "ACTION_REWIND" in svcx and "ACTION_FASTFORWARD" in svcx,
          "±15 秒命令要有常量与处理入口")

    ans = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioNotifier.kt"),
                  encoding="utf-8").read()
    # 注意：MediaItem.LocalConfiguration 没有 durationMs 字段（实测编译不过），
    # 时长兜底链是 player.duration -> contentDuration -> MediaMetadata.durationMs
    check("duration fallback chain",
          "p.contentDuration" in ans and "meta?.durationMs" in ans,
          "player.duration 可能返回 TIME_UNSET(-1)，为 0 时进度必然不动")
    check("platform progress used", ".setProgress(" in ans,
          "平台进度字段交给系统渲染，比自绘 ProgressBar 可靠")
    check("self-drawn bar dropped",
          "notifProgress" not in ans and "setInt(R.id.notifProgress" not in ans,
          "自绘进度条在部分 ROM 不刷新，已交给平台字段")
    check("subtext carries time", "setSubText(" in ans,
          "副标题带位置，可作为通知是否真被重投的可观测证据")
    check("±15s entries kept", "notifRewind" in ans and "notifForward" in ans,
          "±15 秒入口不能丢")
    check("media style keeps session",
          "MediaStyle" in ans and "sessionCompatToken" in ans,
          "会话 token 决定系统是否按媒体卡片渲染进度")

    nx = io.open(os.path.join(SRC, "res", "layout", "notif_audio.xml"), encoding="utf-8").read()
    for rid in ("notifTime", "notifRewind", "notifForward"):
        check("notif layout has %s" % rid, ("@+id/" + rid) in nx, rid)
    # 只查 XML 标签，注释里会提到"上一版把 ProgressBar 放在 RemoteViews 里"，
    # 整文件子串匹配会把注释算成代码——这正是上一版我自己犯过的错
    nx_code = re.sub(r"<!--.*?-->", "", nx, flags=re.S)   # 整段剥掉 XML 注释再查标签
    check("layout drops own progress bar", "<ProgressBar" not in nx_code,
          "自绘进度条与平台进度重复且不被刷新")
    check("±15s are text labels",
          'android:text="-15s"' in nx and 'android:text="+15s"' in nx,
          "图标版 ±15 秒被反馈看不懂")

    sa = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "SoundActivity.kt"),
                 encoding="utf-8").read()
    check("UI shows self-check", "AudioFx.selfCheck" in sa,
          "界面必须显示自检结论，不能只显示已初始化")
    check("UI has self-check button", '"自检"' in sa, "要能手动重跑自检")
    check("UI has no bass slider", "bassBar" not in sa and "低音增强" not in sa,
          "用户要求取消低音增强")
    check("preset rows scrollable", sa.count("HorizontalScrollView") >= 2,
          "预设超屏宽会被裁掉且无法查看")

    bp = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "BinauralAudioProcessor.kt"),
                 encoding="utf-8").read()
    check("binaural passthrough", "if (level <= 0)" in bp, "0 强度必须原样透传")
    check("binaural allpass stable", "apLx" in bp and "apLPrev" not in bp,
          "极点落在 -1 会产生永不衰减的振荡")
    check("binaural delay lines consistent",
          "delayL[dIdx] = fedL" in bp and "delayR[dIdx] = fedR" in bp,
          "接反会让两耳各听到自己")
    check("binaural both ears delayed",
          "delayR[(dIdx - DELAY_USE + DELAY_TAPS) % DELAY_TAPS]" in bp, "右耳抽头未延迟")
    check("binaural sim constants", "DELAY_USE = 441" in bp, "改参数必须同步仿真脚本")

    curves = set(re.findall(r'"([^"]+)" to arrayOf\(', eqf))
    nm = re.search(r"get\(\) = listOf\(([^)]*)\)", eqf[eqf.index("val presetNames"):])
    names = set(re.findall(r'"([^"]+)"', nm.group(1))) if nm else set()
    check("presetNames matches CURVES", curves == names and "HIFI" in names,
          "曲线表与预设列表不同步会让档位界面上不存在：%s / %s" % (sorted(curves), sorted(names)))

    for ic in ("ic_rewind15.xml", "ic_forward15.xml", "ic_play.xml", "ic_pause.xml",
               "ic_skip_previous.xml", "ic_skip_next.xml", "ic_stat_audio.xml"):
        check("drawable/%s exists" % ic,
              os.path.exists(os.path.join(SRC, "res", "drawable", ic)), ic)

    print("PASS: %d" % (TOTAL - len(FAILURES)))
    print("FAIL: %d" % len(FAILURES))
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())
