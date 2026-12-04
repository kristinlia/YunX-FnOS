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
            reconcileDownloadDirOverride()
            AppDatabase.get()
            Log.i("YunX-Server", "data=${dataDir.absolutePath} download=${downloadDir().absolutePath}")
            Runtime.getRuntime().addShutdownHook(Thread { AppDatabase.checkpointOnExit() })
            initialized = true
        }
    }

    /**
     * 下载根目录。优先级：
     * 0) 安装/升级时置的一次性覆盖标记（`YUNX_DOWNLOAD_DIR_OVERRIDE=1`）——直接采用 `YUNX_DOWNLOAD_DIR`，
     *    保证「安装向导里填的下载目录」一定生效，不会被旧版本留在 prefs 里的值盖掉；
     * 1) 网页「设置 → 下载目录」保存的自定义路径（存在 prefs 里，运行中改完立刻生效）；
     * 2) 环境变量 `YUNX_DOWNLOAD_DIR`（安装向导填的那个）；
     * 3) 数据目录下的 downloads。
     */
    fun downloadDir(): File {
        val configured = System.getenv("YUNX_DOWNLOAD_DIR")?.takeIf { it.isNotBlank() }
        if (overrideOn() && configured != null) {
            val f = File(configured.trim())
            if (f.isAbsolute) return f
        }
        val custom = runCatching {
            com.yunx.app.data.prefs.SettingsRepository().downloadDirUri
        }.getOrNull()
        if (!custom.isNullOrBlank()) {
            val f = File(custom.trim())
            if (f.isAbsolute) return f
        }
        return if (configured != null) File(configured) else File(AppContext.dataDir, "downloads")
    }

    private fun overrideOn(): Boolean = System.getenv("YUNX_DOWNLOAD_DIR_OVERRIDE")?.trim() == "1"

    /**
     * 把安装向导里填的下载目录落成设置项，并清除一次性标记。
     *
     * 不做这一步的话，旧版本写在 java.util.prefs 里的 `download_dir_uri` 会一直压过环境变量，
     * 表现为「安装时改了下载目录，装完还是老地方」。
     */
    private fun reconcileDownloadDirOverride() {
        if (!overrideOn()) return
        val dir = System.getenv("YUNX_DOWNLOAD_DIR")?.trim().orEmpty()
        if (dir.isEmpty()) return
        runCatching {
            com.yunx.app.data.prefs.SettingsRepository().downloadDirUri = dir
            Log.i("YunX-Server", "下载目录覆盖生效：$dir（已写入设置）")
        }.onFailure { Log.w("YunX-Server", "写下载目录设置失败：${it.message}") }

        val envFile = System.getenv("YUNX_ENV_FILE")
        if (!envFile.isNullOrBlank()) {
            runCatching {
                val f = File(envFile)
                if (f.isFile && f.canWrite()) {
                    val text = f.readLines().map {
                        if (it.startsWith("YUNX_DOWNLOAD_DIR_OVERRIDE=")) "YUNX_DOWNLOAD_DIR_OVERRIDE=0" else it
                    }
                    f.writeText(text.joinToString("\n") + "\n")
                    Log.i("YunX-Server", "已清除一次性覆盖标记：$envFile")
                }
            }
        }
    }
}
