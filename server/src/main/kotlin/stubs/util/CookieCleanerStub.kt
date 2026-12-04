package com.yunx.app.util

/**
 * 服务端没有 JCEF，也就没有「浏览器 Cookie 池」需要清理。
 * 保留同名对象是为了让各 AccountRepository 的退出登录逻辑原样复用。
 */
object CookieCleaner {

    fun clearCookiesForDomains(domains: List<String>) = Unit

    suspend fun clearCookiesAndWait(domains: List<String>, timeoutMs: Long = 1500L) = Unit
}
