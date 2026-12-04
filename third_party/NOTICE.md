# 第三方代码来源与许可

本仓库的 fnOS 原生包依赖三份第三方源码，均为上游开源项目，改动点记录在下方。

## gopeed-1.9.2（主内核：BT / 磁力 / HTTP）

- 上游：https://github.com/GopeedLab/gopeed
- 版本：v1.9.2（`codeload` 源码包原样引入）
- 许可：GPL-3.0（见 `gopeed-1.9.2/LICENSE`）
- 本仓库改动：**无代码改动**。仅额外放入 `cmd/web/dist/index.html` 作为占位文件——该目录是 `cmd/web/main.go` 里 `//go:embed dist/*` 的目标，上游发布流程会先把前端产物 `ui/dist` 拷进来再编译，源码包里没有这个目录，缺了会直接编译失败。YunX 自带网页界面，不使用 Gopeed 自带 UI。
- 为什么不升到 1.9.3：1.9.3 的 BT 实现加种子后会让内核 `fatal`（goroutine 卡在 `net/http.(*Transport).dialConn`），所以在 1.9.3 修复前，BT/磁力/HTTP 必须留在 1.9.2。

编译：`go build -tags web -trimpath -ldflags "-s -w" ./cmd/web`（`CGO_ENABLED=0 GOOS=linux GOARCH=amd64`）。

## gopeed-1.9.3（ed2k 内核）

- 上游：https://github.com/GopeedLab/gopeed
- 版本：1.9.3
- 许可：GPL-3.0（见 `gopeed-1.9.3/LICENSE`）
- 本仓库改动：
  1. `internal/protocol/ed2k/config.go`
     - `defaultServerList`：改为实测 TCP 可连的 9 台服务器
     - `defaultServerMet`：`upd.emule-security.org` → `www.gruk.org`（原域名会被网关拦成 HTML，是 OOM 崩溃诱因）
     - `defaultNodesDat`：改为 `edk.peerates.net/nodes.dat`
     - 新增 `defaultListenPort = 4662` / `defaultUDPPort = 4663`（原为 0，等于不监听、LowID）
  2. `internal/protocol/ed2k/fetcher.go`
     - `DefaultConfig()` 使用固定监听端口
     - 新增 `sanitizeConfig()`：纠正老任务持久化下来的失效引导配置（失效 server.met / nodes.dat、`listenPort=0`）
     - 启动后打印 `[ed2k] client started: cfgListen=... boundTCP=... boundUDP=...` 便于确认端口真正绑定
  3. `go.mod`：追加 `replace github.com/monkeyWie/goed2k => ../goed2k`

编译目标：`./cmd/web`（**必须带 `-tags web`**），交叉编译 `GOOS=linux GOARCH=amd64`。

## goed2k

- 上游：https://github.com/monkeyWie/goed2k
- 许可：MIT（见 `goed2k/LICENSE`）
- 本仓库改动：
  1. `protocol/server/server_met.go`：`server.met` 解析加固——非法文件头直接返回错误，`count` 不得超过剩余字节数（原逻辑会把 HTML 错误页的 `"<hea"` 当成服务器数量，`make` 出 16 亿条切片导致 72 GB OOM 崩溃）
  2. 新增 `cmd/metdump`：`go run ./cmd/metdump <server.met url>`，打印可解析的服务器 IP:port 列表，用于探活

## 分发注意

三份源码均保持原许可证文件。若你二次分发本仓库或由其构建的二进制，请一并遵守：

- gopeed（GPL-3.0，两个版本）：分发二进制时提供对应源码
- goed2k（MIT）：保留版权声明
- 本项目（AGPL-3.0）：以同协议开源，并提供完整源码
