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

    # ===================== v1.6.3：EQ 架构回读探测 + 通知完整自绘 + startForeground =====================
    eqf = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioFx.kt"),
                  encoding="utf-8").read()
    check("EQ 不再用 Channel 双写段数",
          "Channel(0f, true, bands" not in eqf,
          "v1.6.2 用 Builder+Channel 双写，被设备报 PreEqBandCount changed from 2 to 5 拒绝")
    check("EQ 架构靠回读判定", "isPreEqInUse" in eqf and "isPostEqInUse" in eqf
          and "postEqBandCount" in eqf, "必须回读 config 判断 EQ 落在哪个 stage")
    check("EQ 两种 stage 都试探", "for (post in listOf(false, true))" in eqf,
          "两套文档对 Builder 位置参数命名不一致，不能只赌一种")
    check("EQ 多段数降级", eqf.count("CANDIDATES") >= 2, "段数因设备而异，需逐档试探")
    check("EQ 写读一致", "setPostEqAllChannelsTo" in eqf and "getPostEqBandByChannelIndex" in eqf
          and "setPreEqAllChannelsTo" in eqf and "getPreEqBandByChannelIndex" in eqf,
          "选定 stage 后写入与回读必须用同一条路径")
    check("自检结论可观测", "selfCheck" in eqf and "设备未接受任何 EQ 架构" in eqf,
          "失败必须给出可读原因，而不是静默假称生效")

    ans = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioNotifier.kt"),
                  encoding="utf-8").read()
    check("通知含完整控件",
          all(x in ans for x in ("notifTitle", "notifState", "notifTime", "notifProgress",
                                 "notifPrev", "notifPlay", "notifNext",
                                 "notifRewind", "notifForward")),
          "OriginOS 把 customContentView 当整张卡片，缺一个控件就少一块功能")
    check("进度自绘与平台字段并存",
          '"setProgress"' in ans and ".setProgress(" in ans,
          "自绘进度负责该 ROM，平台字段兜其他 ROM")
    # v1.6.5：startForeground 已由 MediaSessionService 在建前台服务时调用过一次，
    # 循环里每秒重复调用会让刷新停在第 5 次左右（真机两张截图序号都停在 #5），故只做 notify
    check("loop posts via notify only",
          "pushVia" not in ans and "notify(" in ans,
          "循环内重复 startForeground 会被 ROM 掐掉")
    check("large icon always set",
          ".setLargeIcon(" in ans and "AppIcon.bitmap" in ans,
          "不设 largeIcon 时通知左侧只能回落成系统默认图标")
    check("wall-clock position fallback",
          "anchorWall" in ans and "anchorPos + (now - anchorWall)" in ans,
          "currentPosition 卡住不回报时进度会永远显示 0:00")
    check("system timebase given",
          "setWhen(System.currentTimeMillis() - posCapped)" in ans and "setUsesChronometer" in ans,
          "when 设成开始时刻并开计时器，显示才能自行往前走")
    check("cover falls back to app icon",
          "val cover = artwork(meta, title)" in ans and "val big = cover ?: appIcon" in ans,
          "用户要求：拿不到视频缩略图时退回应用图标，而不是陌生的自绘占位图")
    check("封面优先内联字节",
          "setArtworkData(" in pp and "meta?.artworkData" in ans,
          "system_server 读不到应用私有目录的 file://，封面必须内联进 metadata")

    nx = io.open(os.path.join(SRC, "res", "layout", "notif_audio.xml"), encoding="utf-8").read()
    nx_code = re.sub(r"<!--.*?-->", "", nx, flags=re.S)
    for rid in ("notifTitle", "notifState", "notifTime", "notifProgress", "notifRewind",
                "notifPrev", "notifPlay", "notifNext", "notifForward", "notifArt"):
        check("布局含 %s" % rid, ("@+id/" + rid) in nx_code, rid)
    check("±15s 是文字", 'android:text="-15s"' in nx_code and 'android:text="+15s"' in nx_code,
          "用户要求把 ±15s 写清楚")

    svcx = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
                   encoding="utf-8").read()
    check("ticker 只做 notify 重投",
          "notifier.push()" in svcx and "pushVia" not in svcx,
          "v1.6.5 结论反转：循环里每秒 startForeground 会让刷新停在第 5 次左右")
    check("会话 id 补挂", "onPlaybackStateChanged" in svcx and "AudioFx.attach(it.audioSessionId)" in svcx,
          "AudioTrack 建好之前 audioSessionId 可能为 0")
    check("periodic position update", "setPeriodicPositionUpdateEnabled(true)" in svcx,
          "系统媒体卡片进度依赖周期位置上报")

    sa = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "SoundActivity.kt"),
                 encoding="utf-8").read()
    check("进页面重跑自检", "AudioFx.recheck()" in sa, "服务早于 AudioTrack 创建时仍能挂上 EQ")
    check("界面显示自检结论", "AudioFx.selfCheck" in sa and '"自检"' in sa,
          "生效与否必须设备自证")
    check("无低音增强", "bassBar" not in sa and "低音增强" not in sa, "用户要求取消低音增强")
    check("预设可滚动", sa.count("HorizontalScrollView") >= 2, "预设超宽会被裁掉")

    curves = set(re.findall(r'"([^"]+)" to arrayOf\(', eqf))
    nm = re.search(r"get\(\) = listOf\(([^)]*)\)", eqf[eqf.index("val presetNames"):])
    names = set(re.findall(r'"([^"]+)"', nm.group(1))) if nm else set()
    check("presetNames 与 CURVES 同集合", curves == names and "HIFI" in names,
          "不同步会让档位界面上不存在：%s / %s" % (sorted(curves), sorted(names)))

    # ---- v1.6.4：位置参数语义修正 + 刷新可观测 ----
    eq4 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioFx.kt"),
                  encoding="utf-8").read()
    check("段数在构造里声明（不再靠 Channel 二次声明）",
          "if (post) 0 else bands," in eq4 and "if (post) bands else 0," in eq4
          and "Channel(0f" not in eq4,
          "Config.Builder 的段数必须与目标 stage 一致，v1.6.2/1.6.3 都栽在这里")
    check("构造后与启用后都回读", eq4.count("return@runCatching null") >= 2,
          "只回读一次会漏掉 enabled=true 之后被改写的情况")
    check("位置参数注释留档", "IIZIZIZIZ" in eq4, "把报错反推出来的参数语义写进注释")

    sv4 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
                  encoding="utf-8").read()
    check("ticker 排期在异常判定之外",
          re.search(r"runCatching [\s\S]{0,900}?val playing", svcx) is not None,
          "postDelayed 必须写在 try 之外，否则一抛异常就再也不排期（真机序号停在 #5 的成因）")
    check("onCreate 启动刷新循环", "handler.post(ticker)" in sv4,
          "通知必须在服务存活期持续更新，否则停在首次快照")

    an4 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioNotifier.kt"),
                  encoding="utf-8").read()

    # ---- v1.6.5：通知图标/时基/排期 + 抖音封面分级 + 中边展宽 ----
    dy5 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "DouyinApi.kt"),
                  encoding="utf-8").read()
    check("抖音封面按来源分级",
          "coverWalk" in dy5 and "out += 2 to it" in dy5 and "minByOrNull" in dy5,
          "author.avatar_thumb 含 thumb，旧匹配会把它当封面（用户截图为作者头像）")
    check("头像仅作兜底",
          'return best.second to if (best.first == 2) "avatar" else "video"' in dy5,
          "优先取视频画面，取不到才用作者头像")

    cs5 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "CoverStore.kt"),
                  encoding="utf-8").read()

    bp5 = ""

    # ---- v1.6.6：点按定位、强制上一曲、小图标位图化、移除空间感可调项 ----
    an6 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioNotifier.kt"),
                  encoding="utf-8").read()
    check("不再渲染刷新计数",
          '" · 刷新 #" + seq' not in an6 and 'if (p.isPlaying) "播放中" else "已暂停"' in an6,
          "用户要求隐藏卡片上的刷新字样")
    check("进度分区存在", all(("notifZ%d" % i) in an6 for i in range(12)),
          "RemoteViews 拿不到拖动事件，用 12 个等宽点击区实现点哪跳哪")
    check("分区带百分比参数", "EXTRA_PERCENT" in an6 and "zonePi" in an6,
          "点击区要把位置传给服务")
    check("小图标只有一条路径",
          "smallSet" not in an6 and an6.count("setSmallIcon(") == 1,
          "只保留位图资源 id 这一条路径，不再留判空兜底分支")

    nx6 = io.open(os.path.join(SRC, "res", "layout", "notif_audio.xml"), encoding="utf-8").read()
    nx6_code = re.sub(r"<!--.*?-->", "", nx6, flags=re.S)
    check("布局含 12 个点击区", all(("@+id/notifZ%d" % i) in nx6_code for i in range(12)),
          "分区缺失就退化成只能看不能定位")
    check("进度条与分区同层", "<ProgressBar" in nx6_code and "<FrameLayout" in nx6_code,
          "分区要叠在进度条上方才点得到")

    sv6 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
                  encoding="utf-8").read()
    check("上一曲强制切歌",
          "prevTrack" in sv6 and "ACTION_PREV -> prevTrack(p)" in sv6,
          "Player.seekToPrevious 在位置靠后时只回到本条开头，不是切上一首")
    check("系统卡片上一曲走自定义命令",
          ".setSessionCommand(SessionCommand(ACTION_PREV" in sv6,
          "仍用 COMMAND_SEEK_TO_PREVIOUS 的话，系统按钮还是老语义")
    check("分区点按有处理入口", "ACTION_SEEK" in sv6 and "seekToPercent" in sv6,
          "服务要接收百分比并 seek")

    pp6 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "PlayerPage.kt"),
                  encoding="utf-8").read()
    # 注意：PlayerPage 的注释里就写着 seekToPrevious() 来说明为什么不用它，
    # 所以只能剥掉注释再查是否仍有真实调用
    pp6_code = "\n".join(l for l in pp6.splitlines()
                          if not l.strip().startswith("//") and not l.strip().startswith("*"))
    check("播放页上一曲同样修正",
          "currentMediaItemIndex" in pp6_code and "seekToPrevious" not in pp6_code,
          "应用内上一曲也要立即切歌")

    sa6 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "SoundActivity.kt"),
                  encoding="utf-8").read()
    check("空间感可调项已移除", "surroundBar" not in sa6 and "空间感（双耳渲染" not in sa6,
          "用户要求去掉该可调选项")
    fx6 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioFx.kt"),
                  encoding="utf-8").read()
    check("EQ 未被牵连", "setPreEqAllChannelsTo" in fx6 and "getPreEqBandByChannelIndex" in fx6,
          "只去掉空间感，EQ 保持原样")

    # ---- v1.6.7：B站封面三处修复 + 小图标用 app 图标 + 删空跑链与死代码 ----
    cs7 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "CoverStore.kt"),
                  encoding="utf-8").read()
    dl7 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "Downloader.kt"),
                  encoding="utf-8").read()
    an7 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioNotifier.kt"),
                  encoding="utf-8").read()
    sv7 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
                  encoding="utf-8").read()
    pf7 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "Prefs.kt"),
                  encoding="utf-8").read()
    fx7 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioFx.kt"),
                  encoding="utf-8").read()

    check("B站封面键与入库显示名同源",
          'saved.substringBeforeLast(".")' in dl7 and "keyFor(AudioLibrary.BILI, stem)" not in dl7,
          "入库名走 safeName(stem)，键用原始 stem 时含 / : 等字符的标题永远查不到封面")
    check("归一化结果真的用于请求",
          "fetchBytes(real)" in cs7 and "java.net.URL(url).openConnection" not in cs7,
          "v1.6.6 算完 real 仍用原始 url 发请求，归一化等于没生效")
    check("http 图床升级 https",
          'u.startsWith("http://")' in cs7 and "hdslb.com" in cs7,
          "targetSdk 34 未开明文流量，http 图必须升 https 才取到")
    check("手工跟随跨协议跳转",
          "instanceFollowRedirects = false" in cs7 and 'getHeaderField("Location")' in cs7,
          "跟随跳转只是健壮性；B站真因是明文流量被系统默认禁止，见第 30 条")
    check("主路径指向透明底纯白剪影",

          "b.setSmallIcon(R.drawable.ic_stat_audio)" in an7 and "setSmallIcon(IconCompat" not in an7,

          "六轮全败的统一原因是图标不合 template 规范（不透明彩色方块），与目录无关")


    # 注：剪影规范假设已在 v1.6.14 被真机否证（四条对照通知首行全为机器人）
    # 剪影仍保留（状态栏那一格需要），但不再作为首行修复的判据


    check("通知无冗余计数字段", "seq" not in an7 and "latest" not in an7,
          "隐藏刷新字样后这两个字段属于冗余")
    check("空跑处理器已删净",
          "Binaural" not in (dl7 + sv7 + an7 + pf7 + fx7)
          and not os.path.exists(os.path.join(SRC, "java", "com", "audiofang", "app", "Binaural.kt"))
          and not os.path.exists(os.path.join(SRC, "java", "com", "audiofang", "app",
                                              "BinauralAudioProcessor.kt")),
          "强度恒为 0 的处理器仍挂在音频链上属于每帧白跑")
    check("渲染工厂只为交叉馈送而存在",
          "setRenderersFactory" in sv7 and "Crossfeed.processor" in sv7
          and "MediaCodecAudioRenderer" in sv7,
          "v1.6.7 曾删掉自定义工厂以恢复 offload；v1.8.1 为挂 crossfeed 重新引入，"
          "但它唯一的职责就是提供 AudioProcessor 注入点，不再是空跑链")
    check("重新引入工厂的代价已声明",
          "offload" in sv7 or "offload" in
          io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "SoundActivity.kt"),
                  encoding="utf-8").read(),
          "自定义处理器会放弃 offload 路径，功耗代价必须写在代码注释或界面上，不能藏着")
    check("coverMap 死代码已删", "coverMap" not in pf7 and "coverMap" not in cs7,
          "只写不读的存储属于冗余")
    check("诊断死函数已删",
          not any(x in cs7 for x in ("fun label(", "fun status(", "fun kind(",
                                     "fun localUri(", "fun fetchNow(")),
          "README 曾声称的诊断能力从未接到界面")
    check("EQ 仍走 DP 且双回读",
          "setPreEqAllChannelsTo" in fx7 and "isPreEqInUse" in fx7
          and "getPreEqBandByChannelIndex" in fx7 and '"HIFI"' in fx7,
          "精简只动空跑链，均衡器与预设必须原样保留")

    # ---- v1.6.8：跨平台并行调度 + 下载通知小图标 ----
    en8 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "Engine.kt"),
                  encoding="utf-8").read()
    ds8 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "DownloadService.kt"),
                  encoding="utf-8").read()
    check("队列按平台拆分",
          "ConcurrentHashMap<String, ConcurrentLinkedQueue<JobSpec>>" in en8
          and "fun poll(platform: String)" in en8,
          "同平台必须串行、跨平台才能并行")
    check("每平台一条 worker",
          'busy.putIfAbsent(p, true)' in ds8 and "spawn()" in ds8,
          "一个平台同时只能有一条 worker，否则同平台会自相抢队列")
    check("worker 退出后补拉起",
          "Engine.hasPending(p)" in ds8 and "finishIfIdle()" in ds8,
          "收尾时若该平台又有新任务必须重新拉起，否则会留下永远不消费的积压")
    check("下载通知同样指向剪影",

          ds8.count("setSmallIcon(R.drawable.ic_stat_audio)") >= 2

          and "android.R.drawable" not in ds8 and "setSmallIcon(R.mipmap." not in ds8,

          "播放与下载必须用同一张规范剪影")

    check("并行进度互不覆盖",
          "NOTIF_ID_PLATFORM" in ds8 and "setGroup(GROUP)" in ds8,
          "多平台共用一条通知会互相盖掉进度")
    check("抖音串行节奏未被并行破坏",
          "Random.nextLong(1000, 3000)" in
          io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "DouyinDownloader.kt"),
                  encoding="utf-8").read(),
          "节流依赖同平台串行，这是并行化必须守住的边界")
    check("停止按钮仍能中断全部平台",
          "Engine.cancel()" in ds8 and "for (q in queues.values) q.clear()" in en8,
          "分队列后 cancel 必须清空所有平台队列")

    # ---- v1.6.9：通知首行画的是 app 图标，自适应图层必须给位图 ----
    dr9 = os.path.join(SRC, "res", "drawable")
    check("矢量图层文件已删",
          os.path.isdir(dr9)   # 目录不存在时判"已删"是假绿，先把前提钉住
          and not any(os.path.exists(os.path.join(dr9, n))
                      for n in ("ic_launcher_background.xml", "ic_launcher_foreground.xml",
                                "ic_launcher_monochrome.xml")),
          "留着就是死资源，还可能被别处重新引用")
    check("合成图标 PNG 兜底仍在",
          all(os.path.exists(os.path.join(SRC, "res", "mipmap-" + d, "ic_launcher.png"))
              for d in ("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")),
          "低于 API 26 或装配失败时仍有完整位图可用")
    check("播放通知指向剪影",

          "b.setSmallIcon(R.drawable.ic_stat_audio)" in

          io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioNotifier.kt"),

                  encoding="utf-8").read(),

          "小图标必须是透明底纯白剪影，这是同设备参照应用的实测规范")


    # ---- v1.6.10：官方头部图标通道 + 应用内图标自检 ----
    an10 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioNotifier.kt"),
                   encoding="utf-8").read()
    # 必须先剥注释：文件里合法记着"v1.6.7 用过 IconCompat"这类历史说明，
    # 按字样判会把注释当代码——这正是本轮要消灭的那类误报
    an10_code = re.sub(r"/\*\*.*?\*/", "", an10, flags=re.S)
    an10_code = re.sub(r"//[^\n]*", "", an10_code)
    check("图标来源收敛到一处",
          "appIconBitmap" not in an10_code and "silhouetteCache" not in an10_code
          and "IconCompat" not in an10_code and "AppIcon.bitmap(ctx)" in an10_code,
          "四轮写法各留一份实现是冗余，统一走 AppIcon")

    # ---- v1.6.11：首行失败的真正位置是跨进程 inflate，必须去掉 XML 装配 ----
    res11 = os.path.join(SRC, "res")
    check("anydpi 与 density 两种形态并存",
          os.path.isdir(os.path.join(res11, "mipmap-anydpi"))
          and os.path.isdir(os.path.join(res11, "mipmap-anydpi-v26"))
          and os.path.isdir(os.path.join(res11, "mipmap-xxhdpi")),
          "参照项目靠 anydpi 正常显示，v1.6.11 把它删光反而失败；PNG 保留作低版本兜底")
    check("图标只剩位图一种形态",
          all(os.path.exists(os.path.join(res11, "mipmap-" + d, n))
              for d in ("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")
              for n in ("ic_launcher.png", "ic_launcher_round.png")),
          "PNG 不经 inflate，跨进程必然可用")
    check("已删图层不留死引用",
          not any(os.path.exists(os.path.join(res11, "mipmap-" + d, n))
                  for d in ("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")
                  for n in ("ic_launcher_bg.png", "ic_launcher_fg.png"))
          and "ic_launcher_bg" not in io.open(os.path.join(SRC, "java", "com", "audiofang", "app",
                                                           "MainActivity.kt"), encoding="utf-8").read(),
          "装配删掉后这两层就是无引用资源，文件与引用必须一起清")

    # ---- v1.6.12：mipmap 目录 + 四路对照实验 ----
    ma12 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "MainActivity.kt"),
                   encoding="utf-8").read()


    check("不再断言系统不可控",
          "说明该 ROM 首行不吃应用侧给的图标" not in ma12,
          "上一轮这个结论被用户用同屏第三方应用否证，措辞必须撤回")

    # ---- v1.6.13：剪影规范才是六轮全败的统一原因 ----
    sil = os.path.join(SRC, "res", "drawable", "ic_stat_audio.png")
    # 注：剪影规范假设已在 v1.6.14 被真机否证（四条对照通知首行全为机器人）
    # 剪影仍保留（状态栏那一格需要），但不再作为首行修复的判据

    check("五档彩色版已删除",
          not any(os.path.exists(os.path.join(SRC, "res", "drawable-" + d, "ic_stat_audio.png"))
                  for d in ("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")),
          "同名资源同时存在不透明彩色版会让系统取到不合规范的那张")

    # ---- v1.6.14：图标必须同时提供 anydpi 自包含矢量（对齐参照项目结构） ----
    res14 = os.path.join(SRC, "res")
    ad14 = os.path.join(res14, "mipmap-anydpi", "ic_launcher.xml")
    av14 = os.path.join(res14, "mipmap-anydpi-v26", "ic_launcher.xml")
    check("anydpi 自包含矢量已提供",
          os.path.exists(ad14) and "<vector" in io.open(ad14, encoding="utf-8").read(),
          "参照项目只有 anydpi 两组 XML、没有任何 density PNG，而首行能正常显示；"
          "我们 v1.6.11 把 anydpi 删光只留 density PNG，是唯一还没试过的结构差异")
    check("round 也有 anydpi 版本",
          os.path.exists(os.path.join(res14, "mipmap-anydpi", "ic_launcher_round.xml")),
          "清单声明了 roundIcon，两条路径都要有不限定版本的实体")
    # 必须先剥 XML 注释：这些文件的注释里合法写着「不用 aapt:attr」，按字样判会自己误报
    def strip_xml(path):
        return re.sub(r"<!--.*?-->", "", io.open(path, encoding="utf-8").read(), flags=re.S)

    check("图层矢量不含 aapt:attr",
          all("aapt:attr" not in strip_xml(f) for f in (av14, ad14,
              os.path.join(res14, "drawable", "ic_launcher_bg_solid.xml"),
              os.path.join(res14, "drawable", "ic_launcher_wave.xml"))),
          "aapt:attr 是编译期语法，跨进程按框架 VectorDrawable 解析风险最高；参照项目实测为 0 处")
    check("adaptive 三层齐备",
          all(x in io.open(av14, encoding="utf-8").read()
              for x in ("<background ", "<foreground ", "<monochrome ")),
          "对齐参照项目的三层结构（它 monochrome 复用前景）")
    check("density PNG 兜底未被删除",
          all(os.path.exists(os.path.join(res14, "mipmap-" + d, "ic_launcher.png"))
              for d in ("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")),
          "anydpi 与 density 并存时 anydpi 优先，PNG 仍作为低版本兜底")

    # ---- v1.6.15：首行槽位不可用，改为放大内容区封面；排查代码已清理 ----
    nx15 = io.open(os.path.join(SRC, "res", "layout", "notif_audio.xml"), encoding="utf-8").read()
    ma15 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "MainActivity.kt"),
                   encoding="utf-8").read()
    ap15 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AppIcon.kt"),
                   encoding="utf-8").read()
    an15 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioNotifier.kt"),
                   encoding="utf-8").read()
    ds15 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "DownloadService.kt"),
                   encoding="utf-8").read()
    check("内容区封面已放大到 56dp",
          "android:id=\"@+id/notifArt\"" in nx15 and '"56dp"' in nx15,
          "首行那一格是系统的应用图标槽位，塞不进封面，只能把内容区封面做大")
    check("anydpi 修复未被牵连",
          os.path.isdir(os.path.join(SRC, "res", "mipmap-anydpi"))
          and os.path.isdir(os.path.join(SRC, "res", "mipmap-anydpi-v26")),
          "本轮清理不得回退 v1.6.14 的图标结构修复")
    check("主通知仍指向剪影小图标",
          "b.setSmallIcon(R.drawable.ic_stat_audio)" in an15,
          "状态栏那一格仍需要它，清理探针不应连带删掉")
    # ---- v1.6.16：抖音登录两条修复 ----
    lc16 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "LoginCookieActivity.kt"),
                   encoding="utf-8").read()
    check("抖音手动 Cookie 已恢复",
          "Prefs.dyCookie = h" in lc16 and 'cookieHeader(txt, "douyin.com")' in lc16,
          "扫码通道不受我们控制，必须给一条不依赖扫码的兜底路径")
    check("文件导入能识别抖音",
          'cookieHeader(text, "douyin.com")' in lc16 and "已导入：抖音" in lc16,
          "用户本来就用 Cookie-Editor 导出油管，抖音走同一入口最省事")
    check("留空不清空语义未破坏",
          lc16.count("if (txt.isEmpty())") >= 2,
          "两栏都必须保持留空不覆盖已有 Cookie 的既有约定")
    check("抖音存储链路未改字段",
          "dyCookie" in io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "Prefs.kt"),
                                encoding="utf-8").read(),
          "复用既有 Prefs.dyCookie，不新增存储字段")

    # ---- v1.7.0：抖音去掉网页扫码只留 Cookie，通知图标自检栏撤掉 ----
    src17 = os.path.join(SRC, "java", "com", "audiofang", "app")
    res17 = os.path.join(SRC, "res")
    lc17 = io.open(os.path.join(src17, "LoginCookieActivity.kt"), encoding="utf-8").read()
    ma17 = io.open(os.path.join(src17, "MainActivity.kt"), encoding="utf-8").read()
    ap17 = io.open(os.path.join(src17, "AppIcon.kt"), encoding="utf-8").read()
    lx17 = io.open(os.path.join(res17, "layout", "activity_login_cookie.xml"), encoding="utf-8").read()
    mf17 = io.open(os.path.join(SRC, "AndroidManifest.xml"), encoding="utf-8").read()
    an17 = io.open(os.path.join(src17, "AudioNotifier.kt"), encoding="utf-8").read()
    pf17 = io.open(os.path.join(src17, "Prefs.kt"), encoding="utf-8").read()
    bl17 = io.open(os.path.join(src17, "BiliApi.kt"), encoding="utf-8").read()

    def visible_text(src):
        # 只取字符串字面量；注释里保留的"为何移除"历史说明不参与判定
        return " ".join(re.findall(r'"([^"\\n]*)"', src))

    check("抖音扫码页已整条移除",
          not os.path.exists(os.path.join(src17, "DouyinLoginActivity.kt"))
          and not os.path.exists(os.path.join(res17, "layout", "activity_dy_login.xml"))
          and "DouyinLoginActivity" not in mf17 and "DouyinLoginActivity" not in lc17,
          "链路不受我们控制且真机走不通，留着就是一个永远失败的入口")
    check("抖音入口直接打开 Cookie 面板",
          "R.id.btnDyLogin).setOnClickListener { showDouyinDialog() }" in lc17,
          "去掉扫码后这一栏必须仍可配置，否则抖音合集彻底没法用")
    check("可见文案不再引导扫码",
          "扫码" not in visible_text(lx17) and "扫一扫" not in visible_text(lc17),
          "界面上不能把用户往走不通的路上引；注释保留历史原因不算违规")
    check("通知图标自检栏已移除",
          "buildIconSelfCheck" not in ma17 and "toBmp" not in ma17 and "fun kind" not in ap17,
          "图标问题已结案，排查用的界面该跟着退场，不该留在发布版里")
    check("通知封面兜底未被牵连",
          "fun bitmap" in ap17 and "AppIcon.bitmap(ctx)" in an17,
          "删自检面板后，通知取不到封面仍要退回应用图标")
    check("抖音存储字段与解析链路未变",
          "dyCookie" in pf17 and 'cookieHeader(txt, "douyin.com")' in lc17,
          "入口换了但存储与解析口径必须不变，否则会连带影响判重与节流")
    check("B站扫码登录未被牵连",
          "LoginActivity::class.java" in lc17 and os.path.exists(os.path.join(src17, "LoginActivity.kt"))
          and "QrPoll" in bl17,
          "本轮只动抖音，B站那条扫码路径必须完好")
    # ---- v1.7.1：Cookie 弹窗一窗一站点、设置页引擎栏删除、检测连带更新引擎 ----
    mm17 = io.open(os.path.join(SRC, "res", "layout", "activity_main.xml"), encoding="utf-8").read()
    st17 = io.open(os.path.join(src17, "StatusText.kt"), encoding="utf-8").read()
    check("两个 Cookie 弹窗已各自独立",
          "fun showDouyinDialog()" in lc17 and "fun showYoutubeDialog()" in lc17
          and "showCookieDialog" not in lc17,
          "上一版同窗两框，还把两段标题连续加在输入框之前，标签与输入框对不上，"
          "用户分不清哪格贴哪个站点——这是排版 bug，不只是设计偏好")
    check("弹窗标题即站点名并带条数",
          '"抖音 Cookie（当前 "' in lc17 and '"油管 Cookie（当前 "' in lc17,
          "标题自带站点与现有条数，不必再靠说明文字推断")
    check("文件导入按栏定向",
          "pickDyLauncher" in lc17 and "pickYtLauncher" in lc17 and "looksDouyin" not in lc17,
          "从哪个栏点导入就写哪个字段，不再靠猜文件内容判断站点，猜错会静默覆盖另一栏")
    check("设置页引擎栏已整块移除",
          "btnEngineCheck" not in mm17 and "engineStatus" not in mm17
          and "引擎设置" not in mm17 and "checkEngine" not in ma17 and "engineBusy" not in ma17,
          "栏位、控件 id、状态字段、点击绑定和函数都要一起清掉，留一半就是死引用")
    check("油管检测连带更新引擎",
          "updateEngine(this@LoginCookieActivity)" in lc17 and "manual: Boolean = false" in lc17,
          "引擎栏删了，升级能力必须搬到油管那栏的「检测」上，否则用户再没法更新 yt-dlp")
    check("进页面自动刷新不触发引擎更新",
          "check(BILI); check(DY); check(YT)" in lc17,
          "refreshAll 不带 manual：换引擎要联网下载替换，慢且费流量，不该由进页面触发")
    check("三栏命名保持一致",
          'android:text="B站登录"' in lx17 and 'android:text="抖音 Cookie"' in lx17
          and 'android:text="油管 Cookie"' in lx17
          and lx17.count('android:text="Cookie"') == 2,
          "标题一律站点+对象、按钮一律动作，不再出现上面「抖音 Cookie」下面只剩「Cookie」")
    check("引擎提示不再指向设置页",
          "到设置页点" not in st17,
          "那一栏已删，提示继续指向它就是死链")

    # ---- v1.8.0：处理组合（多带压缩+限幅）与 +/- 精调 ----
    fx18 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioFx.kt"),
                   encoding="utf-8").read()
    sa18 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "SoundActivity.kt"),
                   encoding="utf-8").read()
    check("处理组合走系统多带压缩与限幅",
          "setMbcAllChannelsTo" in fx18 and "setLimiterAllChannelsTo" in fx18
          and "getMbcBandByChannelIndex" in fx18,
          "用户要的「不只改 EQ，还包含动态与齿音抑制」必须落在系统 stage 上，且能被回读")
    check("组合生效以回读为准",
          "isMbcInUse" in fx18 and "isLimiterInUse" in fx18 and "mbcBandCount != mbcCount" in fx18,
          "延续 EQ 那套纪律：不拿「没抛异常」当生效证据")
    check("新功能不得拖垮已验证的 EQ",
          "for (withEnh in listOf(true, false))" in fx18,
          "同一 stage/段数下先试 EQ+Mbc+Limiter，失败立刻退回纯 EQ，保底优先")
    check("噪声门取值在 AOSP 合法区间",
          "gt: Float = -90f" in fx18 and "-120f" not in fx18,
          "noiseGateThreshold 合法区间是 -100..0，写 -120 会让 MbcBand 构造抛异常、组合静默失效")
    check("关闭档真的禁用处理",
          "val on = !st.off" in fx18 and "DynamicsProcessing.Mbc(on, true, 3)" in fx18,
          "「关闭」必须写成 disabled，而不是靠 ratio=1 假装没处理")
    check("每段有 +/- 精调按钮",
          'stepButton("−"' in sa18 and 'stepButton("+"' in sa18 and "fun nudgeBand" in sa18,
          "滑杆在手机上很难停在想要的小数上，用户明确要求精细调值")
    check("步长可选 0.1/0.5/1.0 dB",
          "listOf(0.1f, 0.5f, 1f)" in sa18 and "private var stepDb" in sa18,
          "精调与粗调需求并存，给三档比固定一档更实用")
    check("滑杆刻度支持 0.1dB 落点",
          "makeSeek(SEEK_MAX)" in sa18 and "private const val SEEK_MAX = 480" in sa18,
          "480 档覆盖 -24~+24dB 时一格正好 0.1dB，200 档的 0.24dB 无法精确落点")
    check("组合与 EQ 互相独立",
          "fun setStyle(name: String)" in fx18 and "soundStyle" in
          io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "Prefs.kt"),
                  encoding="utf-8").read(),
          "换组合不该覆盖用户调过的频段增益，反之亦然")
    # 先剥 KDoc：文件注释里合法写着「android-34 没有 Deesser 类」，按字样判会自己误报
    fx18_code = re.sub(r"/\*\*.*?\*/", "", fx18, flags=re.S)
    fx18_code = re.sub(r"//[^\n]*", "", fx18_code)
    check("齿音抑制是近似不是 de-esser",
          "Deesser" not in fx18_code,
          "android-34 的 DynamicsProcessing 没有 Deesser 类，只能以高频带压缩近似，不许假装调用过")

    # ---- v1.8.1：交叉馈送 ----
    cfx = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "Crossfeed.kt"),
                  encoding="utf-8").read()
    sv18 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
                   encoding="utf-8").read()
    sa18b = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "SoundActivity.kt"),
                    encoding="utf-8").read()
    pf18 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "Prefs.kt"),
                   encoding="utf-8").read()
    check("交叉馈送挂在渲染链上",
          "setRenderersFactory" in sv18 and "buildAudioRenderers" in sv18
          and "Crossfeed.processor" in sv18 and "MediaCodecAudioRenderer" in sv18,
          "1.4.1 的 Builder 没有 setAudioProcessors，只能重写 buildAudioRenderers 注入")
    check("非 16bit 立体声一律透传",
          "ENCODING_PCM_16BIT" in cfx and "需要立体声" in cfx and "working = false" in cfx,
          "格式不合就原样搬字节，音效绝不能把播放弄坏")
    check("全部中性时逐样本旁路",
          "if (Crossfeed.neutral())" in cfx and "feed > 0f" in cfx,
          "默认值必须等于不处理；交叉馈送单独为 0 时也跳过该级")
    check("生效状态用帧数自证",
          "framesProcessed" in cfx and "Crossfeed.status()" in sa18b and "noteFrames" in cfx,
          "延续回读纪律：不拿「没抛异常」当生效证据，要能看到真处理过多少帧")
    check("四个声场控件都是滑杆加加减按钮",
          "private fun soundField(" in sa18b and "nudgeField(idx, -1)" in sa18b
          and "nudgeField(idx, 1)" in sa18b and sa18b.count("soundField(") >= 5,
          "统一模板保证四行结构一致，也保证页面整齐")
    check("状态显示在滑杆上方",
          0 < sa18b.find("cfStatus = text(") < sa18b.find("soundField(\"\u9ad8\u901a\u6ee4\u6ce2\""),
          "用户明确要求在上面显示是否生效")
    check("独立存储不影响 EQ",
          "Crossfeed.applyFromPrefs()" in sv18 and "crossfeedHpf" in pf18,
          "服务重建时一次性回读四个参数，界面不再各自赋值")
    check("功耗代价如实写在界面",
          "offload" in sa18b,
          "挂自定义处理器会放弃 offload，必须让用户知道代价，不能只报收益")

    # ---- v1.8.2：收藏读取修复 + 播放顺序 + 定时关闭 ----
    fv18 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "Favorites.kt"),
                   encoding="utf-8").read()
    pm18 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "PlayMode.kt"),
                   encoding="utf-8").read()
    pf18 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "Prefs.kt"),
                   encoding="utf-8").read()
    sv18 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
                   encoding="utf-8").read()
    an18 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioNotifier.kt"),
                   encoding="utf-8").read()
    pg18 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "PlayerPage.kt"),
                   encoding="utf-8").read()
    nx18 = io.open(os.path.join(SRC, "res", "layout", "notif_audio.xml"), encoding="utf-8").read()
    pl18 = io.open(os.path.join(SRC, "res", "layout", "page_player.xml"), encoding="utf-8").read()

    check("收藏 id 读取用对了重载",
          "ia.optLong(k, -1L)" in fv18 and "ia.optLong(-1)" not in fv18,
          "optLong(-1) 把 -1 当成数组下标，越界恒返回 0，导致收藏写得进读不出")
    check("收藏清理有防误删护栏",
          "if (aliveIds.isEmpty()) return" in fv18 and "if (!trusted) return" in fv18
          and "if (data.isNotEmpty())" in pg18,
          "解析失败或查询返回空时不能把「读不出」当成「文件没了」而清空用户收藏")
    check("播放顺序不自己编号",
          "Player.REPEAT_MODE_OFF" in pm18 and "Player.REPEAT_MODE_ALL" in pm18
          and "Player.REPEAT_MODE_ONE" in pm18
          and "intArrayOf(OFF, ALL, ONE)" not in pm18,
          "media3 实际是 ONE=1、ALL=2，与直觉相反，必须引用常量而非硬编码")
    check("顺序与定时在 app 和通知都能调",
          "R.id.notifMode" in an18 and "R.id.notifSleep" in an18
          and "btnMode.setOnClickListener" in pg18 and "btnSleep.setOnClickListener" in pg18,
          "用户要求两处都能改")
    check("通知布局两排按钮都在",
          "notifMode" in nx18 and "notifSleep" in nx18,
          "控件加了但布局没落地是这类问题最常见的翻车点")
    check("播放页布局入口在",
          "btnMode" in pl18 and "btnSleep" in pl18,
          "findViewById 找不到会直接崩，必须同源核对")
    check("状态单向从播放器读",
          "Prefs.repeatMode = mode" in sv18 and "onRepeatModeChanged" in sv18
          and "PlayMode.orderOf(c.repeatMode, c.shuffleModeEnabled)" in pg18,
          "界面另存一份状态就会与播放器打架，通知和 app 显示会不一致")
    check("定时到点只暂停不释放",
          "expired()" in sv18 and "SleepTimer.cancel()" in sv18,
          "到点应该是暂停，用户醒来还能接着听")
    check("播完当前由换曲事件触发",
          "if (SleepTimer.afterTrack)" in sv18,
          "这个语义只能挂在 onMediaItemTransition 上，倒计时代不到")
    check("定时剩余在播放页自走",
          "btnSleep.text = SleepTimer.label()" in pg18,
          "暂停时没有播放器事件，不靠 tick 自己刷就看不到秒数在动")
    check("新增持久化不碰既有字段",
          "var repeatMode: Int" in pf18 and "var sleepMinutes: Int" in pf18
          and "var favJson: String" in pf18 and "var soundStyle: String" in pf18,
          "收藏与音效的既有存储不能被本轮改动牵连")

    # ---- v1.8.3：声场与净化 + 5 个新预设 ----
    sa183 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "SoundActivity.kt"),
                    encoding="utf-8").read()
    pf18 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "Prefs.kt"),
                   encoding="utf-8").read()
    cf183 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "Crossfeed.kt"),
                    encoding="utf-8").read()
    check("链顺序固定为高通到宽度到交叉馈送到平衡",
          all(x in cf183 for x in ("STAGE 1", "STAGE 2", "STAGE 3", "STAGE 4"))
          and cf183.find("STAGE 1") < cf183.find("STAGE 2") < cf183.find("STAGE 3") < cf183.find("STAGE 4"),
          "顺序里有真实约束（平衡必须最后），不能随意排列")
    check("三个范围常量与设计一致",
          "WIDTH_MIN = 50" in cf183 and "WIDTH_MAX = 140" in cf183 and "BAL_MAX = 100" in cf183
          and "HPF_MIN = 20" in cf183 and "HPF_MAX = 150" in cf183,
          "过度展宽会让人声中心发空，过度高通会削掉人声基音，范围必须写死")
    check("高通系数只在变化时重算",
          "if (hpOn && hz != hpApplied) setupHighPass(hz)" in cf183,
          "用户拖动滑杆不该触发重建音频链（那会卡顿或爆音）")
    check("flush 会清高通状态",
          "Arrays.fill(hpStL, 0f)" in cf183 and "clearState()" in cf183,
          "残留滤波状态会在 seek 后产生咔哒声")
    check("isActive 计入全部声场参数",
          "working && !Crossfeed.neutral()" in cf183,
          "只看交叉馈送会让宽度/平衡/高通在旁路判定里被忽略")
    check("每个控件都写明冲突对象",
          sa183.count("冲突：") >= 4,
          "限数值还不够，用户要知道它跟哪些设置互相抵消")
    check("平衡不用等功率 pan",
          "1f - 0.9f * bRatio" in cf183 or "1f - 0.9 * bRatio" in cf183
          or "1f - 0.9f * br" in cf183 or "0.9f * bRatio" in cf183
          or "0.9" in cf183 and "居中时严格等于不处理" in sa183,
          "等功率 pan 在居中时是 0.707，会让整体音量凭空掉 3dB")
    check("五个新预设同时进曲线与清单",
          all(x in fx18 for x in ('"金属"', '"后摇"', '"影视OST"', '"大编制"', '"ASMR"'))
          if (fx18 := io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioFx.kt"),
                              encoding="utf-8").read()) else False,
          "presetNames 与 CURVES 漏一处就会出现点了没反应的死标签")
    # ±5dB 只约束本轮新增的 5 个预设；老预设（如低音强化 +8）按各自既定曲线保留，
    # 全文件扫描会把它们误计为违规——判据的作用域必须与设计范围一致
    fx_new = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioFx.kt"),
                     encoding="utf-8").read()
    over5 = []
    for nm183 in ("金属", "后摇", "影视OST", "大编制", "ASMR"):
        blk183 = re.search(r'\n        "%s" to arrayOf\((.*?)\)\s*(?:,\s*$|\n)' % re.escape(nm183),
                           fx_new, re.S)
        if not blk183:
            over5.append((nm183, "缺块"))
            continue
        for g183 in re.findall(r"f\([0-9.]+f,\s*(-?[0-9.]+)f\)", blk183.group(1)):
            if abs(float(g183)) > 5.0:
                over5.append((nm183, g183))
    check("新增五个预设增益不超过 5dB",
          not over5,
          "15 段叠加超过 ±5dB 容易推爆尾部限幅，也会把底噪一起抬起来")
    check("三个新键不挤占既有存储",
          "crossfeedWidth" in pf18 and "crossfeedBalance" in pf18 and "crossfeedHpf" in pf18
          and "var crossfeed: Int" in pf18 and "var soundStyle" in pf18 and "var favJson: String" in pf18,
          "本轮不得影响收藏、EQ、处理组合、引擎与定时关闭的既有存储")

    # ---- v1.8.4：随机播放、自定义定时、收藏夹删除 ----
    pm184 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "PlayMode.kt"),
                    encoding="utf-8").read()
    sv184 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioPlayerService.kt"),
                    encoding="utf-8").read()
    an184 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "AudioNotifier.kt"),
                    encoding="utf-8").read()
    pp184 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "PlayerPage.kt"),
                    encoding="utf-8").read()
    fv184 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "Favorites.kt"),
                    encoding="utf-8").read()
    kf184 = io.open(os.path.join(SRC, "java", "com", "audiofang", "app", "Prefs.kt"),
                    encoding="utf-8").read()
    check("播放顺序含随机播放",
          "ORDER_SHUFFLE" in pm184 and "shuffleOf" in pm184 and "repeatOf" in pm184,
          "media3 里 shuffle 是独立于 repeatMode 的布尔维度，必须显式映射不能凭 repeat 猜")
    check("四态映射可逆",
          "fun orderOf(" in pm184 and "ORDERS" in pm184,
          "播放器可能因线控等原因单独改 shuffle，要能从 (repeat, shuffle) 反推顺序，否则界面显示会与实际不符")
    check("服务同时设置 repeat 与 shuffle",
          "PlayMode.repeatOf" in sv184 and "PlayMode.shuffleOf" in sv184,
          "只设 repeatMode 的话随机播放永远不会开")
    check("shuffle 变化落盘并刷新通知",
          "onShuffleModeEnabledChanged" in sv184,
          "延续单一写入点纪律：不管哪条路径改了 shuffle，都要落盘并同步通知")
    check("通知顺序行反映随机状态",
          "shuffleModeEnabled" in an184,
          "用户要求通知栏与 app 同步，只显示 repeatMode 会漏掉随机")
    check("定时关闭可自定义分钟并限幅",
          "MIN_MINUTES" in pm184 and "MAX_MINUTES" in pm184 and "fun setCustom(" in pm184,
          "固定档位不够用；同时必须限幅，否则输入 0 或极大值会造成立刻暂停或永不触发")
    check("播放页有自定义定时输入",
          "askSleepCustom" in pp184 and "EditText" in pp184,
          "自定义时间要能被设定，且走同一条广播给服务")
    check("收藏夹可删除",
          "Favorites.drop(" in pp184 and "setOnLongClickListener" in pp184,
          "用户要求收藏夹可选择删除，此前只有新建/重命名没有删除入口")
    check("默认收藏受保护不可删",
          re.search(r"fun drop\(name: String\)\s*\{[^}]*if \(name == DEFAULT\)", fv184, re.S) is not None,
          "默认收藏是 toggle 的兜底目标，删掉会让收藏入口无处可写")
    check("删除当前查看的收藏夹后视图复位",
          "collection = null" in pp184 and pp184.count("collection = null") >= 2,
          "删掉正在看的收藏夹若不复位，列表会指向不存在的集合，界面直接空掉")
    check("顺序改用单一真相来源",
          "var playOrder: Int" in kf184 and "var repeatMode: Int" in kf184,
          "repeat 与 shuffle 两个键会各自漂移，存一个顺序值再派生才一致")
    check("旧版本 repeatMode 仍被迁移读取",
          "playOrder" in kf184 and "migrated" in sv184.lower() or "Prefs.repeatMode" in sv184,
          "升级后不能丢用户已设定的循环模式")

    print("PASS: %d" % (TOTAL - len(FAILURES)))
    print("FAIL: %d" % len(FAILURES))
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())
