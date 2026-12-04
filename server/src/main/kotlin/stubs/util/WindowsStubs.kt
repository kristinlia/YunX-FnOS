package com.yunx.app.util

/** 服务端没有「阻止系统休眠」的需求：无操作。 */
object WindowsKeepAwake {
    fun acquire() {}
    fun release() {}
}

/** 服务端没有 Windows 通知中心：无操作。 */
object WindowsToastNotifier {
    fun sessionStart() {}
    fun sessionEnd() {}
    fun updateProgress(done: Long, total: Long, line1: String, statusLine: String, speedText: String, title: String) {}
}
