package com.yunx.app.util

import java.io.File

/**
 * 服务端（Linux 无头）侧的平台能力空实现。
 *
 * 桌面版这几个对象分别封装剪贴板、下载目录探测、托盘通知、防休眠。
 * 服务端没有桌面会话，对应能力全部退化为无操作，只为让数据层源码原样编译通过。
 */
object DesktopActions {

    /** 默认下载目录：桌面版取「下载」文件夹；服务端由环境变量指定，兜底到工作目录下的 downloads */
    val defaultDownloadDir: File
        get() {
            val configured = System.getenv("YUNX_DOWNLOAD_DIR")
            return if (!configured.isNullOrBlank()) File(configured) else File(System.getProperty("user.dir"), "downloads")
        }
}
