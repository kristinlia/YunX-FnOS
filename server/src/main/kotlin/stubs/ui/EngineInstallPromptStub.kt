package com.yunx.app.ui

/**
 * 桌面版在「缺 ffmpeg / 引擎」时弹窗引导安装；服务端改为写日志，由管理员在
 * 网页「设置」里手动配置 ffmpeg 路径。
 */
object EngineInstallPrompt {

    enum class Reason { MERGE, PREVIEW }

    fun ask(reason: Reason) {
        com.yunx.app.util.Log.w("EnginePrompt", "缺少 ffmpeg，服务端不会弹窗引导，请在设置里配置 ffmpeg 路径（原因=$reason）")
    }
}
