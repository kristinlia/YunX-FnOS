package com.yunx.app.data.network.video

/**
 * 服务端没有 JCEF 无头浏览器，依赖它的能力（迅雷网页会话刷新、B 站等平台的内嵌登录）
 * 在这里统一返回 null —— 调用方据此走「失败」分支，不会崩。
 */
object HeadlessWebView {

    suspend fun loadAndExtract(
        url: String,
        userAgent: String,
        readyCheckJs: String,
        extractJs: String,
        timeoutMs: Long
    ): String? = null
}
