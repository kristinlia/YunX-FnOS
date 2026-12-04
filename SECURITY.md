# 安全说明

## 本仓库不包含什么

发布前做过全量扫描，以下内容**未入库**：

- 部署配置 `fnos-deploy/.env`（含真实下载目录、宿主机路径）
- 本机绝对路径与用户名（构建脚本注释里的本地路径已泛化）
- 局域网地址、NAS/应用管理密码、投包共享路径
- 任何 `*.jks` / `*.keystore` / `*.p12` / `*.pem` / `*.key` / `*.env` 文件
- 构建产物（`build/`、`release/`、`*.fpk`、内核二进制、`yunx-server.jar`、`app/server/runtime/`）

## 已改造：星海口令解析 API Key

`desktop/.../network/StarSeaConstants.kt` 原先把一个可用的 API Key 硬编码在源码里。现在改为运行期注入：

```kotlin
val API_KEY: String = System.getenv("STARSEA_API_KEY")
    ?.takeIf { it.isNotBlank() }
    ?: System.getProperty("starsea.api.key")
    ?.takeIf { it.isNotBlank() }
    ?: ""
```

- 优先级：环境变量 `STARSEA_API_KEY` > JVM 参数 `-Dstarsea.api.key=` > 空串。
- 为空时只有「中文口令 → pwd_id」这一步失效，其余网盘链路（分享链接解析、下载）不受影响。
- 部署方要使用该功能，请自建/自配该服务，并在 `etc/app.env` 里写 `STARSEA_API_KEY=...`。
- 轮换：改服务端 Key 后重启应用即可，无需改代码。

## 保留但需知悉：迅雷客户端凭据

`desktop/.../network/XunleiConstants.kt` 中的 `CLIENT_ID` / `CLIENT_SECRET` / `APP_CLIENT_ID` / `APP_CLIENT_SECRET` 是**迅雷官方客户端的公开凭据**（来自官方文档与公开开源实现，如 alist 等项目同样使用），不绑定个人账号，也不代表任何用户身份。它们必须随源码提供，否则迅雷网盘的登录/换 Token 链路无法工作。

如果你的使用场景不希望携带这些值，可以改成同样的环境变量注入方式（如 `XUNLEI_APP_CLIENT_SECRET`），代价是需要使用者自行提供。

## 运行时数据都在本地

- 网盘登录凭证由应用加密后存在数据目录（`<data>/`）里，不进入仓库，也不随 FPK 分发。
- 管理密码首次由 `start.sh` 随机生成，之后以数据目录中的 `credentials.json`（哈希）为准，脚本不再覆盖。

## 上报问题

发现仓库中残留敏感信息，请开 Issue 描述文件与行号，不要直接贴出完整密钥值。
