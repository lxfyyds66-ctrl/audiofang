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

    print("PASS: %d" % (TOTAL - len(FAILURES)))
    print("FAIL: %d" % len(FAILURES))
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())
