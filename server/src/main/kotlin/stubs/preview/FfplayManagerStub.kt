package com.yunx.app.data.preview

import java.io.File

/**
 * 服务端只用到 ffmpeg（DASH 合轨 / TS 重封装），不需要 ffplay 播放窗口。
 * 定位顺序：环境变量 YUNX_FFMPEG → 数据目录下的 bin/ffmpeg → PATH 中的 ffmpeg。
 */
object FfplayManager {

    fun locateFfmpeg(): File? {
        System.getenv("YUNX_FFMPEG")?.takeIf { it.isNotBlank() }?.let { p ->
            File(p).takeIf { it.isFile }?.let { return it }
        }
        File(com.yunx.app.AppContext.dataDir, "bin/ffmpeg").takeIf { it.isFile }?.let { return it }
        val path = System.getenv("PATH").orEmpty()
        for (dir in path.split(File.pathSeparator)) {
            if (dir.isBlank()) continue
            val f = File(dir, "ffmpeg")
            if (f.isFile && f.canExecute()) return f
        }
        return null
    }
}
