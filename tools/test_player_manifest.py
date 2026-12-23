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

    # ===================== v1.6.0：通知与音效 =====================
    svcx = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
                   encoding="utf-8").read()
    check("periodic position update enabled",
          "setPeriodicPositionUpdateEnabled(true)" in svcx,
          "系统媒体控制与锁屏进度依赖会话周期位置上报")
    check("custom provider installed",
          "setMediaNotificationProvider(" in svcx,
          "OriginOS 实测：交回 Media3 默认 provider 后通知只剩三个按钮，无进度线无封面")
    check("binaural processor wired into renderer",
          "MediaCodecAudioRenderer" in svcx and "Binaural.processor" in svcx,
          "不挂进音频渲染器就不会生效")
    check("±15s actions handled",
          "ACTION_REWIND" in svcx and "ACTION_FASTFORWARD" in svcx,
          "±15 秒命令必须在服务侧有常量与处理入口")

    an = os.path.join(SRC, "java", "com", "audiofang", "app", "AudioNotifier.kt")
    check("self-drawn notifier present", os.path.exists(an), "缺少自绘通知实现")
    if os.path.exists(an):
        ans = io.open(an, encoding="utf-8").read()
        check("notif buttons include ±15s",
              "R.id.notifRewind" in ans and "R.id.notifForward" in ans,
              "通知卡片缺少 ±15 秒按钮")
        check("notif progress driven",
              '"setProgress"' in ans and "setMax" in ans,
              "通知进度条未被赋值，永远停在 0")
        check("artwork inlined as bitmap", "setImageViewBitmap" in ans and "setLargeIcon" in ans,
              "传 URI 会被 system_server 权限挡住，必须内联位图")
        check("placeholder artwork present", "placeholderBitmap" in ans,
              "无封面时会回退成系统机器人图标")
        check("media style keeps session",
              "MediaStyle" in ans and "sessionCompatToken" in ans,
              "丢会话 token 会连带影响锁屏与系统媒体控制")

    nx = io.open(os.path.join(SRC, "res", "layout", "notif_audio.xml"), encoding="utf-8").read()
    for rid in ("notifArt", "notifProgress", "notifTime", "notifRewind", "notifPrev",
                "notifPlay", "notifNext", "notifForward"):
        check("notif layout has %s" % rid, ("@+id/" + rid) in nx, rid)

    pp5 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "PlayerPage.kt"),
                  encoding="utf-8").read()
    check("artwork inlined into metadata", "setArtworkData(" in pp5,
          "封面要内联进 MediaMetadata，供锁屏与系统卡片使用")
    check("valid picture type constant",
          "PICTURE_TYPE_FRONT_COVER" in pp5 and "PICTURE_TYPE_MEDIA_ART" not in pp5,
          "MediaMetadata 没有 PICTURE_TYPE_MEDIA_ART")
    check("duration fed to metadata", "setDurationMs(" in pp5,
          "缺时长则进度条没有量程")

    # 本轮真实缺陷的防复发守卫：曲线表与预设列表必须同步，否则新增档位在界面上"消失"
    fx2 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioFx.kt"),
                  encoding="utf-8").read()
    curves = set(re.findall(r'"([^"]+)" to arrayOf\(', fx2))
    names_m = re.search(r'get\(\) = listOf\(([^)]*)\)',
                        fx2[fx2.index("val presetNames"):])
    names = set(re.findall(r'"([^"]+)"', names_m.group(1))) if names_m else set()
    check("presetNames matches CURVES",
          curves == names and "HIFI" in names,
          "曲线表与预设列表不一致（v1.6.0 前 HIFI 只在 CURVES 里，界面上看不到）：%s / %s"
          % (sorted(curves), sorted(names)))
    check("BassBoost removed", "bassFx" not in fx2, "用户要求取消低音增强")
    check("EnvironmentalReverb removed",
          "reverbFx" not in fx2 and "setReverbLevel" not in fx2,
          "混响是拖尾来源，必须移除")
    check("band freq converted from mHz", "/ 1000f" in fx2,
          "getBandFreqRange 返回毫赫，不换算会让频率标注与预设插值错位 1000 倍")
    check("DynamicsProcessing multi-band path",
          "VARIANT_FAVOR" in fx2 and "DP_FREQS" in fx2,
          "没有 DP 多段均衡，频段数受厂商限制")
    check("surround drives binaural", "Binaural.level" in fx2, "空间感应驱动 crossfeed")

    sa2 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "SoundActivity.kt"),
                  encoding="utf-8").read()
    check("UI has no bass slider", "bassBar" not in sa2 and "低音增强" not in sa2,
          "界面仍留着低音增强滑杆")
    check("UI shows active engine", "AudioFx.engineLabel" in sa2,
          "必须显示实际生效引擎，否则无法判断 DP 是否可用")
    check("preset row scrollable", sa2.count("HorizontalScrollView") >= 2,
          "预设与自定义档位超出屏宽会被裁掉且无法查看（v1.6.0 实测缺陷）")

    bp = os.path.join(SRC, "java", "com", "audiofang", "app", "BinauralAudioProcessor.kt")
    check("binaural processor exists", os.path.exists(bp), "缺少双耳处理器")
    if os.path.exists(bp):
        bps = io.open(bp, encoding="utf-8").read()
        check("passthrough when level=0", "if (level <= 0)" in bps, "0 强度必须原样透传")
        check("odd-byte tail preserved", "while (src.hasRemaining()) out.put(src.get())" in bps,
              "丢字节会表现为持续杂音")
        check("int16 saturation", "32767f" in bps and "-32768f" in bps, "缺饱和处理会溢出爆音")
        check("allpass stable (no pole at -1)",
              "apLx" in bps and "apLPrev" not in bps,
              "极点落在 -1 会产生永不衰减的奈奎斯特振荡")
        check("delay lines name-consistent",
              "delayL[dIdx] = fedL" in bps and "delayR[dIdx] = fedR" in bps,
              "接反会让两耳各听到自己，crossfeed 实际为零")
        check("both ears delayed",
              "delayR[(dIdx - DELAY_USE + DELAY_TAPS) % DELAY_TAPS]" in bps,
              "右耳抽头未延迟会破坏耳间时延")
        check("sim constants still match", "DELAY_USE = 441" in bps,
              "仿真脚本按 441 移植，改这里必须同步仿真")

    for ic in ("ic_rewind15.xml", "ic_forward15.xml", "ic_star.xml", "ic_delete.xml"):
        check("drawable/%s exists" % ic,
              os.path.exists(os.path.join(SRC, "res", "drawable", ic)), ic)

    rt = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
                 encoding="utf-8").read()
    check("ACTION_SEEK zone handler removed or kept consistent",
          ("ACTION_SEEK" in rt) == ("notifZ0" in nx),
          "服务与布局的通知点击区实现必须一致")

    print("PASS: %d" % (TOTAL - len(FAILURES)))
    print("FAIL: %d" % len(FAILURES))
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())
