# 云析 YunX · 飞牛 fnOS 原生版

把 [YunX-Desktop](https://github.com/tidain/YunX-Desktop) 的数据层改造成**无头 Linux 服务端 + 原生 FPK**，直接在飞牛（fnOS）应用中心手动安装，**不依赖 Docker**。安装后由飞牛桌面打开网页管理界面（默认 `8088` 端口），支持网盘分享解析与磁力 / BT / ed2k 下载。

本仓库是**精简版**：只保留构建 fnOS 原生包所需的源码（约 1.4 MB 自有代码 + 5.6 MB 第三方内核源码）。桌面 GUI、浏览器扩展、安装器、便携包脚本等一概不在其中，需要完整桌面工程请去上游 `tidain/YunX-Desktop`。

> 第三方打包，非飞牛官方应用。**版本 1.0.5（生产模式）** · 开发者 **kris-Li** · 仓库地址：<https://github.com/kristinlia/YunX-FnOS>。许可证见 [LICENSE](./LICENSE)（AGPL-3.0）。

**装完怎么登录：** 浏览器打开 `http://<NAS-IP>:8088`，用户名 `admin`，初始密码 `Yunx@123456`。安装/升级都会把密码重置回这个默认值，首次登录后请到「设置 → 修改管理密码」改掉。

## 它做了什么

| 维度 | 上游桌面版 | 本仓库（fnOS 原生） |
| --- | --- | --- |
| 界面 | Compose Desktop 窗口 | 浏览器网页（`server` 模块提供，静态资源内嵌） |
| 运行形态 | Windows exe / 便携包 | FPK 应用，`start.sh` 拉起包内自带裁剪 JRE |
| 依赖 | Windows 系统环境 | 不依赖宿主 Java / Docker |
| 下载内核 | 单 Gopeed | 双内核按协议分流：BT/磁力/HTTP → `gopeed`（1.9.2）；ed2k → `gopeed-ed2k`（1.9.3） |

为什么是两个内核版本来分工：

1. **ed2k 只在 Gopeed 1.9.3+ 才注册**，所以 ed2k 侧必须用 1.9.3；本仓库的 1.9.3 还做了三件事：替换失效的服务器列表 / `server.met` / Kad `nodes.dat` 源，固定监听 `4662/TCP`、`4663/UDP`，并对**老任务持久化下来的失效引导配置**做运行期纠正（`sanitizeConfig`）——否则「装了新内核，老任务还是老行为」。
2. **1.9.3 的 BT 实现会崩**（加种子后内核整片 `fatal`，goroutine 卡在 `net/http.(*Transport).dialConn`，官方原版与自编译版表现一致），所以 BT / 磁力 / HTTP 侧必须留在 1.9.2。
3. **server.met 解析加固**（goed2k）：原逻辑会把 HTML 拦截页的首字节当作服务器数量，构造 16 亿条切片直接 OOM 崩溃；现在非法文件头直接报错并校验条数边界。

另外修复了三处工程性问题：FPK 安装时按 md5（而非字节数）判断内核是否需要覆盖；续传成功后清空残留 `errorMsg`；续传遇 `task not found` 时回落重建任务。

## 目录

```
.
├─ core/              共享数据层（网络 / 下载 / 数据库 / 凭证 / 偏好），无 GUI 依赖
├─ server/            无头服务端（HttpApi、静态网页 UI、AppContainer）+ 平台空实现 stubs
├─ fnos-fpk-native/   FPK 骨架（manifest、cmd 钩子、app/server/start.sh、图标、向导）
├─ third_party/
│   ├─ gopeed-1.9.2/  主内核源码（BT / 磁力 / HTTP，GPL-3.0，官方 v1.9.2 源码）
│   ├─ gopeed-1.9.3/  ed2k 内核源码（GPL-3.0），已含 ed2k 改动
│   ├─ goed2k/        ed2k 协议库源码（MIT），已含 server.met 加固
│   └─ NOTICE.md      第三方源码出处与改动清单
├─ scripts/build-fpk.sh  一条命令从源码编到 FPK
├─ build-fpk.py       打 FPK 的脚本（纯 Python，无需额外依赖）
├─ settings.gradle.kts / build.gradle.kts / gradle.properties
└─ gradlew / gradlew.bat
```

`core/` 与上游 `desktop/src/main/kotlin` 的差别：移除了 UI、预览播放（JavaFX）、JCEF 视频解析、浏览器桥、Windows 专属实现（DPAPI 密钥、托盘、剪贴板、文件选择、Toast、系统代理读取、自更新与内核下载）。这些能力在服务端由 `server/src/main/kotlin/stubs/` 的对应实现接管。

## 从源码到 FPK：一条命令

前置只要三样**工具链**，**不需要任何预编译二进制**：

- **JDK 17**，`JAVA_HOME` 指向它（jlink 要用 `jmods`）
- **Go 1.24.x**
- **Python 3**

```bash
export JAVA_HOME=/path/to/jdk-17
./scripts/build-fpk.sh
# → dist/yunx-native-<manifest 里的 version>.fpk
```

脚本按顺序做五件事：`:server:fatJar` → 编译 `gopeed`（1.9.2）→ 编译 `gopeed-ed2k`（1.9.3）→ `jlink` 出 Linux 运行时 → `python build-fpk.py`。

### 在 Windows / macOS 上也能出 Linux 包

`jlink` 支持交叉产出：只要把 `--module-path` 指向**一台 Linux x64 JDK 17 的 `jmods` 目录**，Windows 上的 `jlink` 照样能生成 Linux 运行时。

```bash
JLINK_MODULE_PATH=/path/to/linux-jdk-17/jmods ./scripts/build-fpk.sh
```

实测：这样交叉生成的运行时与线上包里的运行时 **108 个文件逐个 MD5 相同**，可以认为等价。

### 手动分步（想知道每一步在做什么时看这里）

| 步骤 | 命令 | 产物 |
| --- | --- | --- |
| 1 | `./gradlew :server:fatJar && cp server/build/libs/yunx-server.jar fnos-fpk-native/app/server/` | `yunx-server.jar` ≈ 11.6 MB |
| 2 | `cd third_party/gopeed-1.9.2 && CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -tags web -trimpath -ldflags "-s -w" -o ../../fnos-fpk-native/app/server/gopeed/gopeed ./cmd/web` | 主内核 ≈ 38.6 MB |
| 3 | `cd third_party/gopeed-1.9.3 && CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -tags web -trimpath -ldflags "-s -w" -o ../../fnos-fpk-native/app/server/gopeed/gopeed-ed2k ./cmd/web` | ed2k 内核 ≈ 39.7 MB |
| 4 | `jlink --module-path $JAVA_HOME/jmods --add-modules java.base,java.instrument,java.logging,java.management,java.security.sasl,java.naming,java.net.http,java.xml,java.prefs,java.security.jgss,java.transaction.xa,java.sql,jdk.crypto.ec,jdk.httpserver,jdk.localedata,jdk.management,jdk.unsupported,jdk.zipfs --strip-debug --no-header-files --no-man-pages --compress=2 --output fnos-fpk-native/app/server/runtime` | 运行时 ≈ 46.9 MB |
| 5 | `python build-fpk.py fnos-fpk-native dist` | `dist/yunx-native-<ver>.fpk` |

几个必须注意的坑：

- 内核构建目标必须是 **`./cmd/web` + `-tags web`**；用 `./cmd/gopeed` 编出来的是 CLI 版，启动会报 `flag provided but not defined: -A` 并反复重启。
- `-tags web` 会 `go:embed` 掉 `cmd/web/dist`，而源码包本身不带前端构建产物。仓库里放了一个占位 `cmd/web/dist/index.html` 让编译通过；YunX 自己提供网页界面，不使用 Gopeed 自带 UI。想要 Gopeed 原生界面，先在 `third_party/gopeed-1.9.2/ui` 里 `npm ci && npm run build` 再编译。
- `third_party/gopeed-1.9.3/go.mod` 里已有 `replace github.com/monkeyWie/goed2k => ../goed2k`，直接在本仓库内编译即可，无需额外拉源码。
- `gradle/wrapper/gradle-wrapper.properties` 固定 **Gradle 8.12**，`distributionUrl` 指向腾讯云镜像（`services.gradle.org` 在国内经常连不上）。可换回官方源，或直接用本机 Gradle 8.12+。

### 校验参考（1.0.5 生产版实测）

| 产物 | 大小 |
| --- | --- |
| `yunx-native-1.0.5.fpk`（源码全构建版） | 71,787,139 B，见 Release |
| `gopeed`（1.9.2 源码构建） | 40,517,816 B |
| `gopeed-ed2k`（1.9.3 源码构建） | 41,615,544 B |
| `yunx-server.jar` | 约 11.6 MB |
| `runtime/`（jlink 18 模块） | 46.9 MB / 108 文件 |

## 安装向导与默认凭据

安装向导只问两个目录，不再要求设置密码：

| 项 | 说明 |
| --- | --- |
| 数据目录 | 数据库、内核缓存、下载分片的根目录，默认 `/vol1/@appdata/yunx-native/data` |
| 下载目录 | 成品文件落盘位置，默认 `<数据目录>/downloads`，可直接填 `/vol1/1000/<用户名>/downloads` |

**初始管理密码固定为 `Yunx@123456`（登录名 `admin`）。** 安装或升级都会把 `<数据目录>/credentials.json` 备份成
`credentials.json.bak.<时间戳>` 再重建，所以每次装完都能用这个默认密码登录，不会出现"设了密码却登不进"。
首次登录后请立刻到网页「设置 → 修改管理密码」改成自己的。

目录授权在两处完成：

- 安装/升级回调里：`/vol*/@appdata/*` 这类系统目录走 `chown yunx-native`，用户自有目录（如 `/vol1/1000/...`）走 `setfacl -R -m u:yunx-native:rwx`，不动原属主
- `start.sh` 启动时再兜一次底；仍不可写会明确打日志，而不是悄悄换目录

安装时填的下载目录带一次性覆盖标记（`YUNX_DOWNLOAD_DIR_OVERRIDE=1`），服务端首次启动会用它覆盖旧版本留在
`java.util.prefs` 里的 `download_dir_uri`，然后自动把标记清回 `0`。这就是 1.0.1 及更早版本「向导里改了下载目录却不生效」的根因。


## 忽略清单会不会影响构建？

不会。被 `.gitignore` 挡掉的全是「可再生产物」或「运行期配置」，没有任何一份是编译要读的源码：

| 被忽略的路径 | 影响编译 | 影响打 FPK | 从哪来 |
| --- | --- | --- | --- |
| `.gradle/`、`.kotlin/`、`build/`、`*/build/` | 否 | 否 | Gradle 自动生成 |
| `app/server/yunx-server.jar` | 否 | **是（必需）** | 脚本第 1 步产物 |
| `app/server/gopeed/gopeed` | 否 | **是（必需）** | 脚本第 2 步从 `third_party/gopeed-1.9.2` 编译 |
| `app/server/gopeed/gopeed-ed2k` | 否 | **是（必需）** | 脚本第 3 步从 `third_party/gopeed-1.9.3` 编译 |
| `app/server/runtime/` | 否 | **是（必需）** | 脚本第 4 步 `jlink` 生成，约 47 MB |
| `*.fpk`、`dist/` | 否 | 否 | 打包脚本输出 |
| `.env` | 否 | 否 | 运行期配置，安装时由 `install_callback` 生成 `etc/app.env` |

唯一的操作差异：因为 git 不跟踪空目录，**刚克隆下来的仓库不存在 `app/server/gopeed/` 这个目录**，`scripts/build-fpk.sh` 里的 `mkdir -p` 就是为此准备的；`app/server/runtime/` 由第 4 步的 `jlink` 自己创建（`jlink` 要求输出目录不存在，所以脚本不会预先建它）。

## 安装与首次使用

1. 飞牛「应用中心 → 手动安装 → 从 NAS 添加」，选中 fpk；
2. 若提示「未经验证应用」，点同意；
3. 打开 `http://<NAS 地址>:8088`，默认账号 `admin` / 密码 `Yunx@123456`（1.0.2 起固定，安装向导里的密码栏不再生效）；
4. 登录后到「设置 → 修改密码」改成自己的，改完写进 `<应用根>/etc/app.env` 的 `YUNX_PASSWORD`，此后不会被覆盖。

访问方式：

- 桌面图标是直连 `http://<NAS 地址>:8088`。飞牛不会给手动安装的第三方 FPK 注册统一网关反代（`/app-center/v1/config/detail` 返回 `control.showRoute=0`），所以入口只能声明 `protocol=http / port=8088`；
- 飞牛后台开了「强制 HTTPS」后，桌面内嵌的 `http` iframe 会被浏览器按混合内容拦掉（控制台 `Mixed Content ... requested an insecure frame`），这是浏览器策略，不是应用问题；
- 应用已兼容反代前缀（1.0.5 起）：`normalizePath()` 会剥掉 `/apps/<appname>/`、`/app/<appname>/` 等前缀再路由，前端 `API_BASE` 跟随当前页面路径，因此可以挂在 Lucky / NPM 等外部反代的**子路径**下使用。

## 反向代理（可选，仅在开了强制 HTTPS 时才有必要）

目标：后台是 `https://<NAS>:5667`，想用 `https://<NAS>:8443/yunx/` 访问云析，浏览器不再报混合内容。

前提：反代要能把请求转到 `http://127.0.0.1:8088`，且**尾斜杠要剥前缀**（`/yunx/api/login` → `/api/login`）。本应用两种都能吃（剥前缀、不剥前缀都行），但剥掉最省事、日志也干净。

### Nginx / Nginx Proxy Manager

在 NAS 上跑一个 Nginx（NPM 也行，等同下面这段），新增一条 `server`：

```nginx
server {
    listen 8443 ssl;
    server_name nas.local;

    ssl_certificate     /path/to/fullchain.pem;
    ssl_certificate_key /path/to/privkey.pem;

    # 种子/直链文件可能很大，别让 nginx 先 413
    client_max_body_size 0;
    proxy_read_timeout 3600s;
    proxy_send_timeout 3600s;

    location /yunx/ {
        proxy_pass http://127.0.0.1:8088/;   # 尾斜杠 = 剥掉 /yunx 前缀
        proxy_http_version 1.1;
        proxy_set_header Host              $host;
        proxy_set_header X-Real-IP         $remote_addr;
        proxy_set_header X-Forwarded-For   $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header Upgrade           $http_upgrade;
        proxy_set_header Connection        "upgrade";
        proxy_buffering off;                 # 下载进度/日志是流式的
    }
}
```

访问 `https://<NAS>:8443/yunx/`。注意**结尾必须带斜杠**，否则前端算出来的 `API_BASE` 会少一层。

Nginx Proxy Manager 里的等价配置（网页表单）：

| 字段 | 值 |
| --- | --- |
| Domain Names | `nas.local` |
| Scheme / Forward Hostname / Forward Port | `http` / `127.0.0.1` / `8088` |
| Custom locations | location `/yunx/`，forward `127.0.0.1:8088`，勾选 **Strip Path Prefix**（等价 `proxy_pass .../`） |
| Advanced | 粘上面 `client_max_body_size 0;`、`proxy_buffering off;`、两个 `timeout 3600s;` |

### Lucky

「Web 服务 → 添加 Web 服务 → 子规则」：

| 字段 | 值 |
| --- | --- |
| 前端域名 | `https://<NAS>:8443` |
| 子规则类型 | 反代 |
| 路径前缀 | `/yunx` |
| 后端地址 | `http://127.0.0.1:8088` |
| 去掉路径前缀 | **开**（对应 nginx 的 `proxy_pass .../`） |
| WebSocket | 开（可选，不开也能用） |

### 两个必须知道的限制

1. **反代救不了桌面图标**。桌面 iframe 的 URL 由飞牛按 `{protocol}://{当前浏览器 hostname}:{port}{path}` 拼，我们的入口只能写 `http`+`8088`；只要你是从 `https://<NAS>:5667` 打开飞牛桌面，这个 iframe 一定被混合内容拦掉。反代只解决「自己敲地址用 https 访问」。
2. **想让桌面图标在强制 HTTPS 下可用，目前没有低成本解法**：飞牛不给第三方包网关路由（已验证 showRoute=0），改入口不声明 port 会让桌面拼出 `https://<NAS>:5667/`（变成打开飞牛桌面自己）；应用内置自签 TLS 又会在 iframe 里撞证书错误、无法交互确认。实际可行只有两种：**用 `http://<NAS>:5666` 打开飞牛桌面**，或**关掉强制 HTTPS**。

运行期环境变量（可写进 `<应用根>/etc/app.env`）：

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `YUNX_PORT` | `8088` | 网页管理端口 |
| `YUNX_BIND` | `0.0.0.0` | 监听地址 |
| `YUNX_DOWNLOAD_DIR` | `<data>/downloads` | 下载落盘根目录 |
| `YUNX_USERNAME` / `YUNX_PASSWORD` | `admin` / `Yunx@123456` | 首次种子账号密码，登录后请在界面里改并同步到此处 |
| `STARSEA_API_KEY` | 空 | 中文口令解析服务密钥，见 [SECURITY.md](./SECURITY.md) |

## 只读调试接口（生产模式默认关闭）

当前版本按**生产模式**发布：这组只读接口默认不注册，任何已登录用户访问都会得到 `404 接口不存在`。
确实要排「没速度 / 没源 / 端口不通」这类问题时，在 `<应用根>/etc/app.env` 里加一行再重启应用：

```bash
YUNX_DEBUG=1
```

打开后可用的接口：

```bash
GET /api/debug                  # 内核体积、端口、退出码、日志尾部
GET /api/debug/engine           # 两个内核实例的 info / tasks 原文
GET /api/debug/engineRaw?inst=ed2k&path=/api/v1/tasks/<id>/stats   # 内核 stats（peers/速率）
GET /api/debug/probe?port=4662  # NAS 本机 TCP 探活
```

排完记得把这一行删掉。`GET /api/info` 始终可用，返回 `version` 与 `developer`，不涉敏感信息。

## 已知限制

- 只适配 **x86_64**（`platform=x86`），ARM 机型需自行改 `manifest` 并换内核与 JRE。
- ed2k 在 NAT 后默认是 **LowID**：只能主动外连，对端连不进来，可用源与上传积分都会打折。想要 HighID，需要在路由器与虚拟化 NAT 两处都做 `4662/TCP`、`4663/UDP` 端口映射（VMware NAT 不提供 UPnP IGD，内核开 UPnP 无效）。
- 速度主要由**资源本身的存活分享者数量**决定。实测同一冷门 ISO：`totalPeers=7`、`activePeers 2–5`、`150–345 KB/s`，换服务器列表前后 peer 数不变，说明不是发现能力的问题。

## 安全

源码中不含任何个人凭证、部署 `.env`、局域网地址或密钥文件。第三方 API 凭据的处理方式与轮换方法见 [SECURITY.md](./SECURITY.md)。

## 许可与致谢

- 本项目：**AGPL-3.0**（继承上游 YunX-Desktop），见 [LICENSE](./LICENSE)
- `third_party/gopeed-1.9.2`：**GPL-3.0**（[上游](https://github.com/GopeedLab/gopeed) v1.9.2 源码），未做代码改动，仅附占位 `cmd/web/dist` 供 `go:embed` 通过
- `third_party/gopeed-1.9.3`：**GPL-3.0**（同上），仅做 ed2k 配置与引导逻辑改动
- `third_party/goed2k`：**MIT**（[上游](https://github.com/monkeyWie/goed2k)），仅做 `server.met` 解析加固
- 上游桌面版：[tidain/YunX-Desktop](https://github.com/tidain/YunX-Desktop)；安卓版：[CYQawa/YunX](https://github.com/CYQawa/YunX)

若你二次分发，请同样以 AGPL-3.0 开源，并保留上述许可证文件与致谢。注意：本仓库包含 GPL-3.0 的 `gopeed` 源码，整体**不能**改标为 Apache-2.0 / MIT 等更宽松的协议发布。
