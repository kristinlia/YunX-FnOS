#!/usr/bin/env python3
"""把 fnos-fpk-native 目录打成可安装的 .fpk。

飞牛安装器要求 fpk 内是 **app.tgz**（app 目录的压缩包），而不是平铺的 app/ 目录
——上一版直接放 app/ 目录，安装时报「解压app.tgz失败」。

结构：
    manifest / ICON.PNG / ICON_256.PNG / config/ / cmd/ / wizard/ / app.tgz

用法：
    python build-fpk.py [源目录] [输出目录]
"""

import gzip
import io
import os
import sys
import tarfile

SRC = sys.argv[1] if len(sys.argv) > 1 else "fnos-fpk-native"
OUTDIR = sys.argv[2] if len(sys.argv) > 2 else "fnos-fpk-native-dist"

FLAT = ["manifest", "config", "cmd", "wizard", "ICON.PNG", "ICON_256.PNG", "LICENSE"]

MTIME = 1764547200  # 固定时间戳，包体可复现


def is_exec(rel: str) -> bool:
    if rel.startswith("cmd/") and rel.count("/") == 1:
        return True
    return rel in ("server/start.sh", "server/runtime/bin/java", "server/gopeed/gopeed")


def add_tree(tar: tarfile.TarFile, base: str, prefix: str = "") -> None:
    """把 base 目录内容按相对路径写入 tar（目录也写入，保证空目录保留）。"""
    for root, dirs, files in os.walk(base):
        dirs.sort()
        rel_root = os.path.relpath(root, base).replace(os.sep, "/")
        rel_root = "" if rel_root == "." else rel_root

        info = tar.gettarinfo(root, (prefix + rel_root).rstrip("/") or ".")
        info.uid = info.gid = 0
        info.uname = info.gname = "root"
        info.mtime = MTIME
        info.mode = 0o755
        tar.addfile(info)

        for fn in sorted(files):
            full = os.path.join(root, fn)
            rel = f"{rel_root}/{fn}" if rel_root else fn
            info = tar.gettarinfo(full, prefix + rel)
            info.uid = info.gid = 0
            info.uname = info.gname = "root"
            info.mtime = MTIME
            info.mode = 0o755 if is_exec(rel) else 0o644
            with open(full, "rb") as fh:
                tar.addfile(info, fh)


def manifest_field(src: str, key: str) -> str:
    with open(os.path.join(src, "manifest"), "r", encoding="utf-8") as f:
        for line in f:
            if line.strip().startswith(key + "="):
                return line.split("=", 1)[1].strip()
    return ""


def build_app_tgz(src: str) -> bytes:
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w", format=tarfile.GNU_FORMAT) as tar:
        add_tree(tar, os.path.join(src, "app"))
    return gzip.compress(buf.getvalue(), compresslevel=9)


def main() -> int:
    if not os.path.isdir(SRC):
        print(f"源目录不存在: {SRC}")
        return 1
    missing = [n for n in FLAT if not os.path.exists(os.path.join(SRC, n))]
    if missing:
        print("缺少必需文件:", ", ".join(missing))
        return 1
    if not os.path.isdir(os.path.join(SRC, "app")):
        print("缺少 app 目录")
        return 1

    app_tgz = build_app_tgz(SRC)
    print(f"app.tgz: {len(app_tgz)} bytes")

    buf = io.BytesIO()
    # 注意：manifest 放第一个条目，部分安装器要求如此
    with tarfile.open(fileobj=buf, mode="w", format=tarfile.GNU_FORMAT) as tar:
        for entry in ["manifest", "ICON.PNG", "ICON_256.PNG", "config", "cmd", "wizard", "LICENSE"]:
            full = os.path.join(SRC, entry)
            if not os.path.exists(full):
                continue
            if os.path.isdir(full):
                add_tree(tar, full, prefix=entry + "/")
            else:
                info = tar.gettarinfo(full, entry)
                info.uid = info.gid = 0
                info.uname = info.gname = "root"
                info.mtime = MTIME
                info.mode = 0o644
                with open(full, "rb") as fh:
                    tar.addfile(info, fh)

        info = tarfile.TarInfo("app.tgz")
        info.size = len(app_tgz)
        info.mode = 0o644
        info.uid = info.gid = 0
        info.uname = info.gname = "root"
        info.mtime = MTIME
        tar.addfile(info, io.BytesIO(app_tgz))

    os.makedirs(OUTDIR, exist_ok=True)
    name = f"{manifest_field(SRC, 'appname')}-{manifest_field(SRC, 'version')}.fpk"
    out = os.path.join(OUTDIR, name)
    with open(out, "wb") as fh:
        fh.write(gzip.compress(buf.getvalue(), compresslevel=9))
    print(f"已生成 {out} ({os.path.getsize(out)} bytes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
