#!/usr/bin/env python3
"""回归测试：发布步骤的变更清单生成逻辑。

运行方式（任意位置均可）：python3 tools/test_release_changelog.py

原用于 .github/workflows/release.yml

It executes the real shell text taken out of the workflow file, so the workflow
itself is the thing under test - not a copy of it.
"""
import os
import re as _re
import shutil
import subprocess
import sys
import tempfile

WF = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                  ".github", "workflows", "release.yml")


# ---- 标准库实现的极简 workflow 解析（不引入第三方依赖）----
def parse_run_blocks(text):
    """按 YAML 块缩进提取每个 "- name: X" 步骤的 run 正文。

    返回 {job_name: {step_name: run_text}}。只识别本项目用到的结构：
    jobs: <job>: steps: - name: ... / run: | ...
    """
    lines = text.split("\n")
    out = {}
    job = None
    step = None
    mode = None
    block_indent = None
    buf = []

    def flush():
        nonlocal step, buf, mode
        if job and step and mode == "run":
            out.setdefault(job, {})[step] = "\n".join(buf).rstrip("\n") + "\n"
        step_keep = step
        buf = []
        return step_keep

    for raw in lines:
        if not raw.strip() or raw.lstrip().startswith("#"):
            if mode == "run" and step is not None:
                # 空行与注释同属脚本正文，必须按块缩进裁剪，否则会多出一层缩进
                if block_indent is None and raw.strip():
                    block_indent = len(raw) - len(raw.lstrip(" "))
                buf.append(raw if block_indent is None else raw[block_indent:])
            continue
        indent = len(raw) - len(raw.lstrip(" "))
        stripped = raw.strip()

        if mode == "run":
            if block_indent is None:
                block_indent = indent
            if indent >= block_indent:
                buf.append(raw[block_indent:])
                continue
            flush()
            mode = None
            block_indent = None

        m = _re.match(r"^([A-Za-z0-9_.-]+):\s*$", stripped)
        if m and indent == 2:
            job = m.group(1)
            step = None
            continue
        m = _re.match(r"^- name: (.+)$", stripped)
        if m:
            step = m.group(1).strip().strip('"').strip("'")
            continue
        if stripped.startswith("run: |") or stripped == "run: |":
            mode = "run"
            buf = []
            block_indent = None
            continue
        if stripped.startswith("run: >"):
            mode = "folded"
            block_indent = None
            continue
        if stripped.startswith("uses:"):
            mode = None
            continue
    flush()
    return out


def step_run(doc, job, step_name):
    return out_run_blocks().get(job, {}).get(step_name)


_CACHE = {}


def out_run_blocks():
    if "d" not in _CACHE:
        _CACHE["d"] = parse_run_blocks(read_file(WF))
    return _CACHE["d"]


FAILURES = []
PASSED = []


def check(name, cond, detail=""):
    if cond:
        PASSED.append(name)
    else:
        FAILURES.append((name, detail))


def run_git(args, cwd, env):
    r = subprocess.run(["git"] + args, cwd=cwd, env=env,
                       capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError("git %s failed: %s" % (" ".join(args), r.stderr.strip()))
    return r.stdout.strip()


def make_repo(n_commits):
    """Build a throwaway git repo with n_commits commits. Tags are added by callers."""
    d = tempfile.mkdtemp(prefix="afx-")
    env = dict(os.environ)
    env.update({
        "GIT_AUTHOR_NAME": "T", "GIT_AUTHOR_EMAIL": "t@t",
        "GIT_COMMITTER_NAME": "T", "GIT_COMMITTER_EMAIL": "t@t",
    })
    run_git(["init", "-q"], d, env)
    for i in range(n_commits):
        with open(os.path.join(d, "f%d.txt" % i), "w") as fh:
            fh.write(str(i))
        run_git(["add", "-A"], d, env)
        run_git(["commit", "-q", "-m", "feat: commit %03d" % i], d, env)
    return d, env


def tag_at(d, env, ref, name):
    run_git(["tag", name, ref], d, env)


def read_file(p):
    with open(p, "r", encoding="utf-8") as fh:
        return fh.read()


def run_step(doc, step_name, cwd, env, extra=None):
    """Run the shell text of a workflow step exactly as GitHub would."""
    body = step_run(None, "publish", step_name)
    if body is None:
        raise LookupError("workflow has no publish step named %r" % step_name)
    sh = os.path.join(cwd, "_step.sh")
    with open(sh, "w", encoding="utf-8") as fh:
        fh.write(body)
    e = dict(os.environ)
    e.update(env)
    e["PATH"] = os.path.join(cwd, "bin") + os.pathsep + e["PATH"]
    r = subprocess.run(["bash", sh], cwd=cwd, env=e, capture_output=True, text=True)
    return r


def install_stub_gh(cwd, captured):
    bindir = os.path.join(cwd, "bin")
    os.makedirs(bindir, exist_ok=True)
    stub = os.path.join(bindir, "gh")
    with open(stub, "w", encoding="utf-8") as fh:
        fh.write("#!/bin/sh\n"
                 "printf '%s\\n' \"$@\" > '" + captured + "'\n"
                 "exit 0\n")
    os.chmod(stub, 0o755)



# ---------------------------------------------------------------- tests
def t1_changelog_lists_only_current_range(doc):
    d, env = make_repo(4)
    tag_at(d, env, "HEAD~3", "v1.0.0")
    tag_at(d, env, "HEAD~1", "v1.5.0")
    tag_at(d, env, "HEAD", "v1.5.1")
    e = dict(env); e["GITHUB_REF_NAME"] = "v1.5.1"; e["PATH"] = os.path.join(d, "bin") + os.pathsep + e["PATH"]
    r = run_step(doc, "Generate changelog", d, env, None) if False else None
    body = step_run(None, "publish", "Generate changelog")
    if body is None:
        return check("T1 changelog step exists", False, "publish job has no 'Generate changelog' step")
    sh = os.path.join(d, "_step.sh")
    open(sh, "w", encoding="utf-8").write(body)
    ee = dict(os.environ); ee.update(env)
    ee["GITHUB_REF_NAME"] = "v1.5.1"
    rr = subprocess.run(["bash", sh], cwd=d, env=ee, capture_output=True, text=True)
    if rr.returncode != 0:
        return check("T1 changelog step runs", False, "exit=%s stderr=%s" % (rr.returncode, rr.stderr.strip()[:300]))
    cl = os.path.join(d, "changelog.md")
    if not os.path.exists(cl):
        return check("T1 writes changelog.md", False, "changelog.md not produced")
    txt = read_file(cl)
    check("T1 lists commits in v1.5.0..v1.5.1", "commit 003" in txt, txt)
    check("T1 excludes older commits", "commit 000" not in txt and "commit 001" not in txt, txt)


def t2_short_hash(doc):
    d, env = make_repo(3)
    tag_at(d, env, "HEAD~1", "v1.0.0")
    tag_at(d, env, "HEAD", "v1.5.1")
    body = step_run(None, "publish", "Generate changelog")
    if body is None:
        return check("T2 short hash present", False, "no 'Generate changelog' step")
    sh = os.path.join(d, "_step.sh"); open(sh, "w", encoding="utf-8").write(body)
    ee = dict(os.environ); ee.update(env); ee["GITHUB_REF_NAME"] = "v1.5.1"
    rr = subprocess.run(["bash", sh], cwd=d, env=ee, capture_output=True, text=True)
    if rr.returncode != 0:
        return check("T2 short hash present", False, "exit=%s %s" % (rr.returncode, rr.stderr.strip()[:200]))
    txt = read_file(os.path.join(d, "changelog.md"))
    import re
    # 条目形如：- <短哈希> <提交主题>
    check("T2 entry carries short hash",
          bool(re.search(r"^- [0-9a-f]{7,40} .*commit 002$", txt, re.M)), txt)


def t3_cap_40(doc):
    d, env = make_repo(45)
    tag_at(d, env, "HEAD~44", "v1.0.0")   # only first commit behind tag => 44 in range
    tag_at(d, env, "HEAD", "v1.5.1")
    body = step_run(None, "publish", "Generate changelog")
    if body is None:
        return check("T3 caps at 40 entries", False, "no 'Generate changelog' step")
    sh = os.path.join(d, "_step.sh"); open(sh, "w", encoding="utf-8").write(body)
    ee = dict(os.environ); ee.update(env); ee["GITHUB_REF_NAME"] = "v1.5.1"
    rr = subprocess.run(["bash", sh], cwd=d, env=ee, capture_output=True, text=True)
    if rr.returncode != 0:
        return check("T3 caps at 40 entries", False, "exit=%s %s" % (rr.returncode, rr.stderr.strip()[:200]))
    lines = [l for l in read_file(os.path.join(d, "changelog.md")).splitlines() if l.startswith("- ")]
    check("T3 caps at 40 entries", len(lines) == 40, "got %d lines" % len(lines))


def t4_no_previous_tag(doc):
    d, env = make_repo(2)
    tag_at(d, env, "HEAD", "v1.0.0")
    body = step_run(None, "publish", "Generate changelog")
    if body is None:
        return check("T4 tolerates missing previous tag", False, "no 'Generate changelog' step")
    sh = os.path.join(d, "_step.sh"); open(sh, "w", encoding="utf-8").write(body)
    ee = dict(os.environ); ee.update(env); ee["GITHUB_REF_NAME"] = "v1.0.0"
    rr = subprocess.run(["bash", sh], cwd=d, env=ee, capture_output=True, text=True)
    ok = rr.returncode == 0
    check("T4 tolerates missing previous tag", ok,
          "exit=%s stderr=%s" % (rr.returncode, rr.stderr.strip()[:250]))
    if ok:
        txt = read_file(os.path.join(d, "changelog.md"))
        check("T4 falls back to full history", "commit 000" in txt and "commit 001" in txt, txt)


def t5_empty_range(doc):
    d, env = make_repo(2)
    tag_at(d, env, "HEAD", "v1.0.0")
    tag_at(d, env, "HEAD", "v1.0.1")
    body = step_run(None, "publish", "Generate changelog")
    if body is None:
        return check("T5 handles empty range", False, "no 'Generate changelog' step")
    sh = os.path.join(d, "_step.sh"); open(sh, "w", encoding="utf-8").write(body)
    ee = dict(os.environ); ee.update(env); ee["GITHUB_REF_NAME"] = "v1.0.1"
    rr = subprocess.run(["bash", sh], cwd=d, env=ee, capture_output=True, text=True)
    if rr.returncode != 0:
        return check("T5 handles empty range", False, "exit=%s %s" % (rr.returncode, rr.stderr.strip()[:200]))
    txt = read_file(os.path.join(d, "changelog.md"))
    check("T5 empty range says so", "本次无新增提交" in txt, txt)


def t6_no_head_pipe(doc):
    body = step_run(None, "publish", "Generate changelog") or ""
    # 只看真正的命令行，注释里提到 `| head` 是刻意留下的警示，不算违规
    code = "\n".join(l for l in body.splitlines() if not l.strip().startswith("#"))
    import re as _re
    check("T6 avoids '| head' under pipefail",
          not _re.search(r"\|\s*head\b", code),
          "step code contains a '| head' pipe")
    full = read_file(WF)
    check("T6 publish checks out full history", "fetch-depth: 0" in full,
          "no fetch-depth: 0 in workflow")


def t7_notes_contains_changelog_and_hashes(doc):
    d, env = make_repo(4)
    tag_at(d, env, "HEAD~2", "v1.5.0")
    tag_at(d, env, "HEAD", "v1.5.1")
    captured = os.path.join(d, "gh_args.txt")
    install_stub_gh(d, captured)
    body_gen = step_run(None, "publish", "Generate changelog")
    body_pub = step_run(None, "publish", "Publish to GitHub Releases")
    if body_gen is None or body_pub is None:
        return check("T7 notes merge changelog + digests", False,
                     "missing steps: gen=%s pub=%s" % (body_gen is not None, body_pub is not None))
    for nm, bd in (("g.sh", body_gen), ("p.sh", body_pub)):
        open(os.path.join(d, nm), "w", encoding="utf-8").write(bd)
    ee = dict(os.environ); ee.update(env)
    ee["GITHUB_REF_NAME"] = "v1.5.1"
    ee["GITHUB_REPOSITORY"] = "lxfyyds66-ctrl/audiofang"
    ee["APK"] = None
    ee["PATH"] = os.path.join(d, "bin") + os.pathsep + ee["PATH"]
    ee.pop("APK", None)
    r1 = subprocess.run(["bash", os.path.join(d, "g.sh")], cwd=d, env=ee, capture_output=True, text=True)
    if r1.returncode != 0:
        return check("T7 notes merge changelog + digests", False, "gen exit=%s %s" % (r1.returncode, r1.stderr.strip()[:200]))
    # publish step expects an APK under incoming/
    inc = os.path.join(d, "incoming")
    os.makedirs(inc, exist_ok=True)
    with open(os.path.join(inc, "audiofang-v1.5.1-arm64.apk"), "wb") as fh:
        fh.write(b"x" * 1234)
    r2 = subprocess.run(["bash", os.path.join(d, "p.sh")], cwd=d, env=ee, capture_output=True, text=True)
    if r2.returncode != 0:
        return check("T7 notes merge changelog + digests", False, "pub exit=%s %s" % (r2.returncode, r2.stderr.strip()[:300]))
    if not os.path.exists(os.path.join(d, "notes.md")):
        return check("T7 notes merge changelog + digests", False, "notes.md not written")
    notes = read_file(os.path.join(d, "notes.md"))
    check("T7 notes contain changelog section", "更新内容" in notes, notes[:400])
    check("T7 notes contain changelog entry", "commit 003" in notes, notes[:400])
    check("T7 notes keep APK SHA-256", "APK SHA-256" in notes, notes[:400])
    check("T7 notes keep signing cert", "签名证书 SHA-256" in notes, notes[:400])
    check("T7 notes keep size", "包体积" in notes, notes[:400])
    args = read_file(captured) if os.path.exists(captured) else ""
    check("T7 gh still gets --repo", "--repo" in args and "lxfyyds66-ctrl/audiofang" in args, args[:300])
    shutil.rmtree(d, ignore_errors=True)


def main():
    if not os.path.exists(WF):
        print("workflow not found:", WF); return 2
    doc = None
    for fn in (t1_changelog_lists_only_current_range, t2_short_hash, t3_cap_40,
               t4_no_previous_tag, t5_empty_range, t6_no_head_pipe,
               t7_notes_contains_changelog_and_hashes):
        try:
            fn(doc)
        except LookupError as e:
            FAILURES.append((fn.__name__, str(e)))
        except Exception as e:
            FAILURES.append((fn.__name__, "ERROR: %r" % (e,)))
    print("PASS: %d" % len(PASSED))
    for n in PASSED:
        print("  ok -", n)
    print("FAIL: %d" % len(FAILURES))
    for n, det in FAILURES:
        print("  not ok -", n)
        if det:
            print("      ", str(det).replace("\n", " | ")[:400])
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())
