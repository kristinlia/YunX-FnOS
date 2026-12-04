#!/usr/bin/env bash
# 从源码一步构建飞牛 fnOS 原生 FPK（不依赖任何预编译二进制）
#
# 前置：
#   JDK 17（JAVA_HOME，含 jmods —— jlink 需要）
#   Go 1.24.x（go）
#   Python 3（python3）
#
# 用法：
#   ./scripts/build-fpk.sh              # 产物到 dist/
#   OUT_DIR=out ./scripts/build-fpk.sh  # 指定输出目录
#
# 想要交叉构建（在 Windows/macOS 上生成 Linux 运行时）：
#   JLINK_MODULE_PATH=/path/to/linux-jdk-17/jmods ./scripts/build-fpk.sh
#   注意：jlink 可执行文件本身仍须来自 JDK 17（任意平台版本均可，只要 jmods 是 Linux x64 的）

set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

: "${JAVA_HOME:?请先 export JAVA_HOME 指向 JDK 17}"
GO_BIN="${GO_BIN:-go}"
PYTHON_BIN="${PYTHON_BIN:-python3}"
OUT_DIR="${OUT_DIR:-dist}"
EC="fnos-fpk-native/app/server"

MODULES="java.base,java.instrument,java.logging,java.management,java.security.sasl,java.naming,java.net.http,java.xml,java.prefs,java.security.jgss,java.transaction.xa,java.sql,jdk.crypto.ec,jdk.httpserver,jdk.localedata,jdk.management,jdk.unsupported,jdk.zipfs"

echo "==> 0/5 准备目录"
mkdir -p "$EC"
[ -x gradlew ] || chmod +x gradlew

echo "==> 1/5 编译服务端 jar（Kotlin）"
./gradlew :server:fatJar --console=plain
cp -f server/build/libs/yunx-server.jar "$EC/yunx-server.jar"

echo "==> 2/5 编译主内核（Gopeed 1.9.2：BT / 磁力 / HTTP）"
# Gopeed 自带网页界面在 YunX 里用不到，但 -tags web 需要 cmd/web/dist 存在才能 go:embed。
if [ ! -f third_party/gopeed-1.9.2/cmd/web/dist/index.html ]; then
  mkdir -p third_party/gopeed-1.9.2/cmd/web/dist
  printf '<!doctype html><meta charset="utf-8"><title>gopeed</title>\n' \
    > third_party/gopeed-1.9.2/cmd/web/dist/index.html
fi
( cd third_party/gopeed-1.9.2 && \
  CGO_ENABLED=0 GOOS=linux GOARCH=amd64 "$GO_BIN" build -tags web -trimpath \
    -ldflags "-s -w" -o "$ROOT/$EC/gopeed/gopeed" ./cmd/web )

echo "==> 3/5 编译 ed2k 内核（Gopeed 1.9.3：去 UPnP + 修引导配置）"
( cd third_party/gopeed-1.9.3 && \
  CGO_ENABLED=0 GOOS=linux GOARCH=amd64 "$GO_BIN" build -tags web -trimpath \
    -ldflags "-s -w" -o "$ROOT/$EC/gopeed/gopeed-ed2k" ./cmd/web )

echo "==> 4/5 生成 Linux x86_64 运行时（jlink，18 个模块）"
if [ -x "$EC/runtime/bin/java" ]; then
  echo "    已存在 $EC/runtime，跳过（要重建请先删除该目录）"
else
  "$JAVA_HOME/bin/jlink" \
    --module-path "${JLINK_MODULE_PATH:-$JAVA_HOME/jmods}" \
    --add-modules "$MODULES" \
    --strip-debug --no-header-files --no-man-pages --compress=2 \
    --output "$EC/runtime"
fi

echo "==> 5/5 打 FPK"
"$PYTHON_BIN" build-fpk.py fnos-fpk-native "$OUT_DIR"

echo
echo "完成，产物："
ls -l "$OUT_DIR"
