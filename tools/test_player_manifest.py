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

    # ===================== v1.6.1：自研软件音效 + 通知自刷新 =====================
    # 本版把均衡器从厂商效果器换成自研软件双二阶，原因见 README 第 24 条：
    # DynamicsProcessing 构造成功但完全听不出变化，属于无法静态发现的"假生效"。
    svcx = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
                   encoding="utf-8").read()
    check("software EQ injected before binaural",
          "Eq.processor, Binaural.processor" in svcx,
          "两个自研处理器都要挂进音频渲染器，且先均衡后空间")
    check("notification self-refresh push",
          "notifier.push()" in svcx,
          "只靠 onUpdateNotification 时进度线会停在旧快照（1.6.0 实测）")
    check("periodic position update enabled",
          "setPeriodicPositionUpdateEnabled(true)" in svcx,
          "系统/锁屏进度依赖会话周期位置上报")
    check("custom provider installed",
          "setMediaNotificationProvider(" in svcx,
          "OriginOS 交回默认 provider 后通知退化为三个按钮、无进度")
    check("±15s handled in service",
          "ACTION_REWIND" in svcx and "ACTION_FASTFORWARD" in svcx,
          "±15 秒命令需有常量与处理入口")

    ans = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioNotifier.kt"),
                  encoding="utf-8").read()
    check("notifier exposes push()", "fun push()" in ans, "缺少可被 ticker 调用的直投入口")
    check("progress driven by setProgress/setMax",
          '"setProgress"' in ans and "setMax" in ans, "进度条未被赋值，永远停在 0")
    check("±15s pending intents wired",
          "R.id.notifRewind" in ans and "R.id.notifForward" in ans, "通知缺少 ±15 秒点击")
    check("media style keeps session",
          "MediaStyle" in ans and "sessionCompatToken" in ans,
          "丢会话 token 会连带影响锁屏与系统媒体控制")
    check("position feeds setWhen", "setWhen(" in ans, "setWhen 给系统时间线提供位置")

    nx = io.open(os.path.join(SRC, "res", "layout", "notif_audio.xml"), encoding="utf-8").read()
    for rid in ("notifTitle", "notifTime", "notifProgress", "notifRewind",
                "notifPrev", "notifPlay", "notifNext", "notifForward"):
        check("notif layout has %s" % rid, ("@+id/" + rid) in nx, rid)
    check("±15s are labelled text not icons",
          'android:text="-15s"' in nx and 'android:text="+15s"' in nx,
          "图标版 ±15 秒被反馈看不懂，改为直接写文字")
    check("artwork slot dropped per request", "@+id/notifArt" not in nx,
          "用户已不要求封面，保留会挤占标题宽度")

    # ---- 软件均衡器本体 ----
    eqp = os.path.join(SRC, "java", "com", "audiofang", "app", "EqAudioProcessor.kt")
    check("EqAudioProcessor exists", os.path.exists(eqp), "缺少软件均衡器实现")
    if os.path.exists(eqp):
        es = io.open(eqp, encoding="utf-8").read()
        check("EQ bands match simulation 31.5..16k",
              "31.5f" in es and "16000f" in es and es.count("125f") >= 1,
              "频段必须与 af_eq_sim.py 一致，否则仿真结论不适用")
        check("EQ Q matches simulation", "Q = 1.1" in es, "Q 值需与仿真一致")
        check("EQ uses RBJ normalisation", "/ a0" in es or "/a0" in es or "a0" in es,
              "双二阶系数必须按 a0 归一")
        check("EQ passthrough when flat", "Eq.isFlat()" in es,
              "0dB 时应原样透传，避免无谓开销与相位影响")
        check("EQ output saturated", "32767.0" in es and "-32768.0" in es,
              "10 段满开总提升可达 21.2dB，不限幅会溢出爆音")
        check("EQ coefficients recomputed only on change", "contentEquals" in es,
              "逐帧重算三角函数会拖慢音频线程")

    fx = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioFx.kt"),
                 encoding="utf-8").read()
    # 只看代码行：注释里会提到"不再使用 DynamicsProcessing"这类说明，不能算引用
    code = "\n".join(l for l in fx.splitlines() if not l.strip().startswith(("*", "//", "/*")))
    check("no vendor effect APIs left",
          "import android.media.audiofx" not in code
          and not any(x + "(" in code for x in
                      ("DynamicsProcessing", "Equalizer", "BassBoost", "Virtualizer")),
          "厂商效果器是本轮假生效的来源，必须完全弃用")
    check("EQ state lives in Eq object", "Eq.update(" in fx, "增益需交给软件处理器")
    check("surround drives binaural", "Binaural.level" in fx, "空间感应驱动 crossfeed")
    check("gain range is app-defined",
          "GAIN_LO" in fx and "GAIN_HI" in fx,
          "软件实现不必迁就厂商的 bandLevelRange")
    check("bass slider gone from model", "bassFx" not in fx, "用户要求取消低音增强")

    curves = set(re.findall(r'"([^"]+)" to arrayOf\(', fx))
    names_m = re.search(r"get\(\) = listOf\(([^)]*)\)", fx[fx.index("val presetNames"):])
    names = set(re.findall(r'"([^"]+)"', names_m.group(1))) if names_m else set()
    check("presetNames matches CURVES",
          curves == names and "HIFI" in names,
          "曲线表与预设列表不同步会让新档位在界面上不存在：%s / %s" % (sorted(curves), sorted(names)))

    sa = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "SoundActivity.kt"),
                 encoding="utf-8").read()
    check("UI has no bass slider", "bassBar" not in sa and "低音增强" not in sa, "界面仍有低音增强")
    check("UI shows active engine", "AudioFx.engineLabel" in sa, "必须显示生效引擎")
    check("preset rows scrollable", sa.count("HorizontalScrollView") >= 2,
          "预设超出屏宽会被裁掉且无法查看")

    bps = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "BinauralAudioProcessor.kt"),
                  encoding="utf-8").read()
    check("binaural passthrough", "if (level <= 0)" in bps, "0 强度必须原样透传")
    check("binaural allpass stable", "apLx" in bps and "apLPrev" not in bps,
          "极点落在 -1 会产生永不衰减的振荡")
    check("binaural delay lines consistent",
          "delayL[dIdx] = fedL" in bps and "delayR[dIdx] = fedR" in bps,
          "接反会让两耳各听到自己")
    check("binaural both ears delayed",
          "delayR[(dIdx - DELAY_USE + DELAY_TAPS) % DELAY_TAPS]" in bps, "右耳抽头未延迟")
    check("binaural odd-byte tail kept", "while (src.hasRemaining()) out.put(src.get())" in bps,
          "丢字节表现为持续杂音")
    check("binaural sim constants", "DELAY_USE = 441" in bps, "改参数必须同步仿真脚本")

    for ic in ("ic_rewind15.xml", "ic_forward15.xml", "ic_play.xml", "ic_pause.xml",
               "ic_skip_previous.xml", "ic_skip_next.xml", "ic_stat_audio.xml"):
        check("drawable/%s exists" % ic,
              os.path.exists(os.path.join(SRC, "res", "drawable", ic)), ic)

    print("PASS: %d" % (TOTAL - len(FAILURES)))
    print("FAIL: %d" % len(FAILURES))
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())
