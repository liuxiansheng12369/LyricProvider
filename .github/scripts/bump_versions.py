#!/usr/bin/env python3
"""
构建前把"源码确实变了"的模块版本号 +1，并自动生成对应的更新说明。

为什么需要：词岛商店按 versionCode 判断有没有新版。上游只改代码、不升版本时，
目录里的版本号纹丝不动，客户端就一直显示"已安装"，用户永远看不到更新。
这里在构建前把本次真有改动的模块升一档（APK 与目录同时变），商店才会提示更新。

规则：
  * 变更来源：git diff <base>..HEAD，base 取上一次目录里记录的 sourceCommit；
    只认 platform/<m>/、thirdparty/<m>/、universal/<m>/ 下的文件；
  * versionCode = max(现有值, 上次目录值 + 1)，只升不降；
  * versionName：上游自己升过就保留上游的，没升就在末段 +1；
  * 顺手写 .github/catalog-notes/<模块>/<新版本>.md，生成目录时直接读进 releaseNotes。
"""

import argparse
import base64
import json
import os
import re
import subprocess
import sys

GRADLE_DIRS = ("platform", "thirdparty", "universal")
VERSION_CODE = re.compile(r"(versionCode\s*=\s*)(\d+)")
VERSION_NAME = re.compile(r'(versionName\s*=\s*")([^"]*)(")')
# 共用代码：改了会进到多数 APK，但不作为"某模块变了"的依据（否则一次全量 25 条都弹更新）
SHARED_PREFIXES = ("common/", "protocol/", "build-logic/", "gradle/", "build.gradle.kts",
                   "settings.gradle.kts", "gradle.properties")
IGNORED_PREFIXES = (".github/", "docs/", ".idea/", "README.md", ".gitattributes", ".gitignore")


def git(root, *args, check=True):
    return subprocess.run(
        ["git", "-C", root] + list(args),
        check=check, capture_output=True, text=True,
    ).stdout


def load_catalog(path):
    """读上一次的目录信封，返回 providerId -> {versionCode, versionName, sourceCommit}。"""
    with open(path, "r", encoding="utf-8") as handle:
        envelope = json.load(handle)
    payload = json.loads(base64.b64decode(envelope["payload"]))
    catalog = {}
    for entry in payload.get("entries", []):
        catalog[entry["providerId"]] = {
            "versionCode": int(entry.get("versionCode") or 0),
            "versionName": entry.get("versionName") or "",
            "sourceCommit": entry.get("sourceCommit") or "",
        }
    return payload.get("catalogRevision", 0), catalog


def module_gradle(root):
    """目录名 -> build.gradle.kts 绝对路径（platform / thirdparty / universal 三个根）。"""
    found = {}
    for parent in GRADLE_DIRS:
        base = os.path.join(root, parent)
        if not os.path.isdir(base):
            continue
        for name in sorted(os.listdir(base)):
            gradle = os.path.join(base, name, "build.gradle.kts")
            if os.path.isfile(gradle):
                found[name] = gradle
    return found


def changed_modules(root, base):
    """git diff 里落在 platform/thirdparty/universal 下的模块名集合。"""
    if not base:
        return set(), []
    if subprocess.run(["git", "-C", root, "cat-file", "-e", base],
                      capture_output=True).returncode != 0:
        print("基线提交 %s 不在本地仓库，跳过差异比对" % base, file=sys.stderr)
        return set(), []
    names = [line for line in git(root, "diff", "--name-only", base, "HEAD").splitlines() if line.strip()]
    modules = set()
    for path in names:
        parts = path.split("/")
        if len(parts) < 3:
            continue
        if parts[0] in GRADLE_DIRS:
            modules.add(parts[1])
    return modules, names


def read_versions(gradle_path):
    with open(gradle_path, "r", encoding="utf-8") as handle:
        text = handle.read()
    code = VERSION_CODE.search(text)
    name = VERSION_NAME.search(text)
    return text, (int(code.group(2)) if code else None), (name.group(2) if name else None)


def bump_patch(version_name):
    """"1.1.0" -> "1.1.1"；"1.20" -> "1.21"；解析不了就原样返回加 .1。"""
    if not version_name:
        return "1.0.0"
    head, sep, tail = version_name.rpartition(".")
    if sep and tail.isdigit():
        return head + "." + str(int(tail) + 1)
    if version_name.isdigit():
        return str(int(version_name) + 1)
    return version_name + ".1"


def commit_subjects(root, base, module):
    """该模块在 base..HEAD 之间的提交标题，用来生成更新说明。"""
    if not base:
        return []
    paths = ["%s/%s" % (parent, module) for parent in GRADLE_DIRS]
    out = git(root, "log", "--full-history", "--no-merges", "--pretty=format:%s",
              base + "..HEAD", "--", *paths, check=False)
    subjects = []
    for line in out.splitlines():
        line = line.strip()
        if line and line not in subjects:  # 上游同名提交很常见，去重
            subjects.append(line)
    return subjects


def write_notes(root, module, version_name, subjects, tag):
    """写 .github/catalog-notes/<模块>/<版本>.md；已有同名文件就不覆盖（尊重手写说明）。"""
    notes_dir = os.path.join(root, ".github", "catalog-notes", module)
    target = os.path.join(notes_dir, version_name + ".md")
    if os.path.isfile(target):
        return None
    os.makedirs(notes_dir, exist_ok=True)
    lines = ["随上游同步重新构建（%s）。" % tag, "", "本次改动："]
    for subject in (subjects or ["本模块代码有更新"]):
        lines.append("- " + subject)
    lines.append("")
    lines.append("")
    lines.append("说明由构建流程按上游提交自动整理。")
    with open(target, "w", encoding="utf-8", newline="\n") as handle:
        handle.write("\n".join(lines) + "\n")
    return target


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo-root", default=".")
    parser.add_argument("--catalog", help="上一次的目录信封文件（catalog/stable.json）")
    parser.add_argument("--base", help="差异基线提交；不给就取目录里的 sourceCommit")
    parser.add_argument("--only", help="强制指定要升的模块，逗号分隔（用于补历史遗漏）")
    parser.add_argument("--tag", default="", help="构建标记，写进更新说明")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    root = os.path.abspath(args.repo_root)
    gradles = module_gradle(root)

    old = {}
    revision = 0
    if args.catalog and os.path.isfile(args.catalog):
        revision, old = load_catalog(args.catalog)

    base = args.base or ""
    if not base and old:
        for item in old.values():
            if item.get("sourceCommit"):
                base = item["sourceCommit"]
                break

    if args.only:
        targets = [name.strip() for name in args.only.split(",") if name.strip()]
        diff_names = []
    else:
        changed, diff_names = changed_modules(root, base)
        targets = sorted(changed & set(gradles))

    if not targets:
        print("没有需要升版本的模块（基线 %s，目录 rev %s）" % (base[:8] or "-", revision))
        return 0

    bumped = []
    for module in targets:
        gradle_path = gradles.get(module)
        if not gradle_path:
            print("跳过（没有 build.gradle.kts）：%s" % module, file=sys.stderr)
            continue
        text, current_code, current_name = read_versions(gradle_path)
        if current_code is None and current_name is None:
            print("跳过（gradle 里找不到版本号）：%s" % module, file=sys.stderr)
            continue

        previous = old.get(module, {})
        old_code = int(previous.get("versionCode") or 0)
        old_name = previous.get("versionName") or ""

        new_code = max(current_code or 0, old_code + 1)
        if not current_name or current_name == old_name:
            new_name = bump_patch(old_name or current_name or "1.0.0")
        else:
            new_name = current_name  # 上游自己升过版本，沿用

        if current_code == new_code and current_name == new_name:
            print("无需改动：%s 已是 %s(%d)" % (module, current_name, current_code or 0))
            continue

        text = VERSION_CODE.sub(lambda m: m.group(1) + str(new_code), text, count=1)
        if current_name is not None:
            text = VERSION_NAME.sub(lambda m: m.group(1) + new_name + m.group(3), text, count=1)

        subjects = commit_subjects(root, base, module)
        notes_path = os.path.join(root, ".github", "catalog-notes", module, new_name + ".md")
        notes = notes_path
        if args.dry_run:
            if os.path.isfile(notes_path):
                notes = None
        else:
            notes = write_notes(root, module, new_name, subjects, args.tag or "本次")
            with open(gradle_path, "w", encoding="utf-8", newline="\n") as handle:
                handle.write(text)

        bumped.append((module, "%s(%d)" % (current_name or "-", current_code or 0),
                       "%s(%d)" % (new_name, new_code), notes))

    print("目录 rev %s，基线 %s" % (revision, base[:8] or "-"))
    for module, before, after, notes in bumped:
        print("  %-16s %s -> %s%s" % (module, before, after,
                                      ("  说明：" + os.path.relpath(notes, root)) if notes else ""))
    print("共 %d 个模块升版本" % len(bumped))

    output = os.environ.get("GITHUB_OUTPUT")
    if output:
        with open(output, "a", encoding="utf-8") as handle:
            handle.write("bumped=%s\n" % ("true" if bumped else "false"))
            handle.write("count=%d\n" % len(bumped))
    return 0


if __name__ == "__main__":
    sys.exit(main())
