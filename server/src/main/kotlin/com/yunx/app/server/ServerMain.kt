package com.yunx.app.server

import com.yunx.app.util.Log

/**
 * 云析 fnOS 原生服务端入口（无 GUI、无 Docker）。
 *
 * 全部配置走环境变量，方便 FPK 的 cmd 脚本注入：
 *   YUNX_PORT            监听端口，默认 8080
 *   YUNX_BIND            监听地址，默认 0.0.0.0
 *   YUNX_DESKTOP_DATA_DIR 数据目录（库、日志、凭证），默认 <用户目录>/.yunx-desktop
 *   YUNX_DOWNLOAD_DIR    下载根目录，默认 <数据目录>/downloads
 *   YUNX_USERNAME        登录用户名，默认 admin
 *   YUNX_PASSWORD        登录密码，留空则首次启动随机生成并写入 initial-password.txt
 */
fun main() {
    val port = System.getenv("YUNX_PORT")?.toIntOrNull() ?: 8080
    val bind = System.getenv("YUNX_BIND")?.takeIf { it.isNotBlank() } ?: "0.0.0.0"

    ServerBootstrap.init()
    Log.i("YunX-Server", "starting, data=${com.yunx.app.AppContext.dataDir}, download=${ServerBootstrap.downloadDir()}")

    // 触发装配：数据库迁移、账号仓库、下载管理器在这里初始化
    AppContainer.downloadManager
    HttpApi(AppContainer, port, bind).start()
}
