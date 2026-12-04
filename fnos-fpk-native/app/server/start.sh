#!/bin/bash
# 云析 YunX 服务端启动脚本（fnOS 原生包，不依赖 Docker）
# 前台运行 java 进程，由 cmd/main 负责后台化与 PID 管理。

set -u

SERVER_DIR="$(cd "$(dirname "$0")" && pwd)"

# 向上找到包含 cmd/ 的应用根目录（兼容 <root>/server 与 <root>/app/server 两种布局）
ROOT="$SERVER_DIR"
while [ "$ROOT" != "/" ]; do
    [ -d "$ROOT/cmd" ] && break
    ROOT="$(dirname "$ROOT")"
done

# 配置文件位置：安装/升级脚本会写 $TRIM_PKGETC/app.env 与 <数据目录>/app.env，
# 这里按优先级找第一个存在的（系统目录优先，数据目录兜底）。
BASE_VAR="${TRIM_PKGVAR:-/vol1/@appdata/yunx-native}"
ENV_FILE=""
for cand in "$ROOT/etc/app.env" "$ROOT/conf/app.env" "$BASE_VAR/app.env" "$BASE_VAR/data/app.env"; do
    if [ -f "$cand" ]; then
        . "$cand"
        ENV_FILE="$cand"
        break
    fi
done
[ -n "$ENV_FILE" ] || ENV_FILE="$ROOT/etc/app.env"

DATA_DIR="${YUNX_DATA_DIR:-$BASE_VAR/data}"
DOWNLOAD_DIR="${YUNX_DOWNLOAD_DIR:-$DATA_DIR/downloads}"
PORT="${YUNX_PORT:-8088}"
BIND="${YUNX_BIND:-0.0.0.0}"
ACCOUNT="${YUNX_USERNAME:-admin}"
# 固定初始密码（安装向导不再让用户填），登录后可在网页「设置 → 修改管理密码」改。
# 密码哈希存在 <数据目录>/credentials.json，只有该文件不存在时这个值才会被用作种子。
PASSWORD="${YUNX_PASSWORD:-Yunx@123456}"

say() {
    echo "[yunx] $*"
}

say "id=$(id 2>/dev/null)"
say "root=$ROOT server=$SERVER_DIR"
say "env data=$DATA_DIR download=$DOWNLOAD_DIR"

writable() {
    mkdir -p "$1" 2>/dev/null && [ -w "$1" ]
}

if ! writable "$DATA_DIR"; then
    for cand in /vol1/@appdata/yunx-native/data /tmp/yunx-native/data; do
        if writable "$cand"; then
            DATA_DIR="$cand"
            say "data dir not writable, fallback: $cand"
            break
        fi
    done
fi

if ! writable "$DOWNLOAD_DIR"; then
    # 用户自定义目录没权限时，先尝试自愈（只有以 root 启动才可能成功）
    if [ "$(id -u 2>/dev/null || echo 1)" = "0" ] && [ -d "$DOWNLOAD_DIR" ]; then
        chown -R yunx-native:yunx-native "$DOWNLOAD_DIR" 2>/dev/null || true
        chmod 775 "$DOWNLOAD_DIR" 2>/dev/null || true
    fi
fi

if ! writable "$DOWNLOAD_DIR"; then
    say "ERROR: 下载目录不可写：$DOWNLOAD_DIR（请在「应用设置 → 访问权限」授权，或改回数据目录）"
    DOWNLOAD_DIR="$DATA_DIR/downloads"
    if ! writable "$DOWNLOAD_DIR"; then
        DOWNLOAD_DIR="/tmp/yunx-native/downloads"
        writable "$DOWNLOAD_DIR" || true
    fi
    say "download dir fallback: $DOWNLOAD_DIR"
fi

say "final data=$DATA_DIR download=$DOWNLOAD_DIR"
say "admin user=$( [ -f "$DATA_DIR/credentials.json" ] && echo 'admin（密码以 credentials.json 哈希为准，可在网页设置里修改）' || echo 'admin（首次启动，使用初始密码 Yunx@123456）' )"

# 只在缺少 app.env 时写一次：之后下载目录/密码都以网页设置为准，
# 每次启动重写会把用户改过的值冲掉。
if [ ! -f "$ENV_FILE" ]; then
    for cand in "$ROOT/etc" "$ROOT/conf" "$DATA_DIR"; do
        [ -w "$cand" ] || mkdir -p "$cand" 2>/dev/null || continue
        [ -w "$cand" ] || continue
        ENV_FILE="$cand/app.env"
        printf 'YUNX_DATA_DIR=%s\nYUNX_DOWNLOAD_DIR=%s\nYUNX_PORT=%s\nYUNX_BIND=%s\nYUNX_USERNAME=%s\nYUNX_PASSWORD=%s\n' \
            "$DATA_DIR" "$DOWNLOAD_DIR" "$PORT" "$BIND" "$ACCOUNT" "$PASSWORD" > "$ENV_FILE" 2>/dev/null || { ENV_FILE=""; continue; }
        chmod 600 "$ENV_FILE" 2>/dev/null || true
        say "wrote default env: $ENV_FILE"
        break
    done
fi

# 内核覆盖判定：按 md5 比对，不能用大小（同源改动很容易编出同字节数，会被误判成"没变化"）
kernel_differs() {
    src="$1"; dst="$2"
    [ -f "$dst" ] || return 0
    if command -v md5sum >/dev/null 2>&1; then
        a=$(md5sum < "$src" 2>/dev/null | tr -d ' -')
        b=$(md5sum < "$dst" 2>/dev/null | tr -d ' -')
        [ "$a" != "$b" ]
    else
        ! cmp -s "$src" "$dst" 2>/dev/null
    fi
}

GOPEED_SRC="$SERVER_DIR/gopeed/gopeed"
GOPEED_DST="$DATA_DIR/gopeed/bin/gopeed.exe"
if [ -f "$GOPEED_SRC" ]; then
    if kernel_differs "$GOPEED_SRC" "$GOPEED_DST"; then
        mkdir -p "$(dirname "$GOPEED_DST")" 2>/dev/null || true
        cp -f "$GOPEED_SRC" "$GOPEED_DST" 2>/dev/null || true
        say "gopeed kernel updated by md5"
    fi
    chmod 755 "$GOPEED_DST" 2>/dev/null || true
    say "gopeed kernel=$GOPEED_DST size=$(wc -c < "$GOPEED_DST" 2>/dev/null | tr -d ' ') md5=$(md5sum < "$GOPEED_DST" 2>/dev/null | tr -d ' -') exec=$([ -x "$GOPEED_DST" ] && echo yes || echo no)"
else
    say "WARN: gopeed kernel missing at $GOPEED_SRC"
fi

# ed2k 专用内核（1.9.3 去 UPnP）：独立进程，BT 侧继续用 1.9.2
ED2K_SRC="$SERVER_DIR/gopeed/gopeed-ed2k"
ED2K_DST="$DATA_DIR/gopeed/bin/gopeed-ed2k.exe"
if [ -f "$ED2K_SRC" ]; then
    if kernel_differs "$ED2K_SRC" "$ED2K_DST"; then
        mkdir -p "$(dirname "$ED2K_DST")" 2>/dev/null || true
        cp -f "$ED2K_SRC" "$ED2K_DST" 2>/dev/null || true
        say "ed2k kernel updated by md5"
    fi
    chmod 755 "$ED2K_DST" 2>/dev/null || true
    say "ed2k kernel=$ED2K_DST size=$(wc -c < "$ED2K_DST" 2>/dev/null | tr -d ' ') md5=$(md5sum < "$ED2K_DST" 2>/dev/null | tr -d ' -') exec=$([ -x "$ED2K_DST" ] && echo yes || echo no)"
else
    say "WARN: ed2k kernel missing at $ED2K_SRC (ed2k 链接不可用)"
fi

export YUNX_PORT="$PORT"
export YUNX_BIND="$BIND"
export YUNX_DESKTOP_DATA_DIR="$DATA_DIR"
export YUNX_DOWNLOAD_DIR="$DOWNLOAD_DIR"
# 安装/升级时置 1：服务端首次启动按它覆盖旧 prefs 里的 download_dir_uri，然后自己清回 0
export YUNX_DOWNLOAD_DIR_OVERRIDE="${YUNX_DOWNLOAD_DIR_OVERRIDE:-0}"
export YUNX_ENV_FILE="$ENV_FILE"
export YUNX_USERNAME="$ACCOUNT"
export YUNX_PASSWORD="$PASSWORD"
export YUNX_VERSION="1.0.3"
export YUNX_DEVELOPER="kris-Li"
# 生产模式：只读调试接口默认关闭。排查问题时在 etc/app.env 里加 YUNX_DEBUG=1 再重启应用。
export JAVA_HOME="$SERVER_DIR/runtime"
export PATH="$SERVER_DIR/runtime/bin:$PATH"
export TZ=Asia/Shanghai

JAVA_BIN="$SERVER_DIR/runtime/bin/java"
chmod 755 "$SERVER_DIR"/runtime/bin/* "$SERVER_DIR"/runtime/lib/jspawnhelper 2>/dev/null || true
say "java=$JAVA_BIN exists=$([ -f "$JAVA_BIN" ] && echo yes || echo no) exec=$([ -x "$JAVA_BIN" ] && echo yes || echo no)"
if [ -x "$JAVA_BIN" ]; then
    "$JAVA_BIN" -version 2>&1 | sed 's/^/[java] /'
else
    say "ERROR: java 不存在或不可执行"
fi

exec "$JAVA_BIN" \
    -Xms64m -Xmx512m \
    -Dfile.encoding=UTF-8 \
    -Duser.timezone=Asia/Shanghai \
    -Djava.util.prefs.userRoot="$DATA_DIR/prefs" \
    -jar "$SERVER_DIR/yunx-server.jar"