package com.yunx.app.server

import com.yunx.app.AppContext
import com.yunx.app.data.db.AppDatabase
import com.yunx.app.util.Log
import java.io.File

/**
 * 服务端启动引导：把桌面版依赖「用户目录 + 偏好」的 AppContext 指到 NAS 的固定目录，
 * 再初始化数据目录与数据库。
 *
 * FPK 的 cmd 脚本会注入 YUNX_DESKTOP_DATA_DIR / YUNX_DOWNLOAD_DIR，因此这里只需要兜底。
 */
object ServerBootstrap {

    @Volatile
    private var initialized = false

    fun init() {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val dataDir = AppContext.dataDir
            listOf(
                dataDir,
                AppContext.dbDir,
                AppContext.cacheDir,
                AppContext.downloadTmpDir,
                AppContext.mergeDir,
                AppContext.filesDir
            ).forEach {
                if (!it.exists() && !it.mkdirs()) {
                    System.err.println("[yunx] 无法创建目录: ${it.absolutePath}")
                }
            }
            AppContext.init()
            AppDatabase.get()
            Log.i("YunX-Server", "data=${dataDir.absolutePath} download=${downloadDir().absolutePath}")
            Runtime.getRuntime().addShutdownHook(Thread { AppDatabase.checkpointOnExit() })
            initialized = true
        }
    }

    /**
     * 下载根目录。优先级：
     * 1) 网页「设置 → 下载目录」保存的自定义路径（存在 prefs 里，运行中改完立刻生效）；
     * 2) 环境变量 `YUNX_DOWNLOAD_DIR`（安装向导填的那个）；
     * 3) 数据目录下的 downloads。
     */
    fun downloadDir(): File {
        val custom = runCatching {
            com.yunx.app.data.prefs.SettingsRepository().downloadDirUri
        }.getOrNull()
        if (!custom.isNullOrBlank()) {
            val f = File(custom.trim())
            if (f.isAbsolute) return f
        }
        val configured = System.getenv("YUNX_DOWNLOAD_DIR")
        return if (!configured.isNullOrBlank()) File(configured) else File(AppContext.dataDir, "downloads")
    }
}
