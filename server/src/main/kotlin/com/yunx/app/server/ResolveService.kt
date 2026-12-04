package com.yunx.app.server

import com.yunx.app.data.download.DownloadPlatform
import com.yunx.app.data.network.BaiduConstants
import com.yunx.app.data.network.C139Constants
import com.yunx.app.data.network.GuangYaConstants
import com.yunx.app.data.network.ILanzouConstants
import com.yunx.app.data.network.LanzouConstants
import com.yunx.app.data.network.Pan115Constants
import com.yunx.app.data.network.Pan123Constants
import com.yunx.app.data.network.QuarkCdn
import com.yunx.app.data.network.QuarkConstants
import com.yunx.app.data.network.ShareLinkParser
import com.yunx.app.data.network.SharePlatform
import com.yunx.app.data.network.UCConstants
import com.yunx.app.data.network.XunleiConstants
import com.yunx.app.data.network.model.DownloadLink
import com.yunx.app.data.network.model.ShareFile
import com.yunx.app.data.network.model.ShareSession
import com.yunx.app.data.repository.ShareResolveRepository
import com.yunx.app.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** 一次解析会话（服务端持有，网页只拿 id） */
data class ShareContext(
    val id: String,
    val platform: SharePlatform,
    val session: ShareSession,
    val link: String,
    val pwd: String?
)

/**
 * 网盘分享解析服务：把桌面版 ResolveViewModel 的状态机搬成无 UI 的纯逻辑。
 *
 * 三段式与桌面版一致：createSession（换 token）→ listFiles（列目录）→ 取直链 → 入队下载。
 * 会话保存在内存里，进程重启后需重新解析（任务本身已落库，可续传）。
 */
class ResolveService(private val c: AppContainer) {

    private val shares = ConcurrentHashMap<String, ShareContext>()
    private val links = ConcurrentHashMap<String, DownloadLink>()

    fun share(id: String): ShareContext? = shares[id]

    suspend fun resolve(link: String, pwd: String?): ShareContext = withContext(Dispatchers.IO) {
        val parsed = ShareLinkParser.parse(link) ?: throw IllegalArgumentException("无法识别分享链接")
        val platform = parsed.platform
        val credential = credentialFor(platform).orEmpty()
        val repo = repoFor(platform)
        val session = repo.createSession(link, pwd, credential).getOrThrow()
        val ctx = ShareContext(UUID.randomUUID().toString().replace("-", ""), platform, session, link, pwd)
        shares[ctx.id] = ctx
        if (shares.size > 200) shares.keys.take(shares.size - 200).forEach { shares.remove(it) }
        Log.i("YunX-Server", "resolved platform=$platform title=${session.title}")
        ctx
    }

    suspend fun listFiles(ctx: ShareContext, dirFid: String?): List<ShareFile> = withContext(Dispatchers.IO) {
        val credential = credentialFor(ctx.platform).orEmpty()
        val fid = dirFid?.takeIf { it.isNotBlank() } ?: defaultDirFid(ctx.platform)
        repoFor(ctx.platform).listFiles(ctx.session, fid, credential).getOrThrow()
    }

    /** 取直链（与桌面版一致：夸克优先免转存，失败回退转存） */
    suspend fun link(ctx: ShareContext, file: ShareFile): DownloadLink = withContext(Dispatchers.IO) {
        val repo = repoFor(ctx.platform)
        val credential = credentialFor(ctx.platform)
        if (credential.isNullOrBlank()) {
            if (!supportsGuest(ctx.platform)) {
                throw IllegalStateException("下载需要先登录${platformName(ctx.platform)}（未登录仅能浏览文件列表）")
            }
            val guest = repo.getGuestShareDownloadLink(ctx.session, file).getOrThrow()
            links[linkKey(ctx, file)] = guest
            return@withContext guest
        }
        val fresh = when (ctx.platform) {
            SharePlatform.QUARK -> c.quarkAccount.getFreshCookie() ?: credential
            SharePlatform.UC -> c.ucAccount.getFreshCookie() ?: credential
            else -> credential
        }
        val noSave = repo.getShareDownloadLinkWithoutSave(ctx.session, file, fresh)
        val link = if (noSave.isSuccess || ctx.platform != SharePlatform.QUARK) {
            noSave.getOrThrow()
        } else {
            repo.getShareDownloadLink(ctx.session, file, fresh).getOrThrow()
        }
        links[linkKey(ctx, file)] = link
        link
    }

    /** 入队下载：请求头规则与桌面版 ResolveViewModel.enqueueDownload 一致 */
    suspend fun enqueue(ctx: ShareContext, file: ShareFile, saveDir: String = "") = withContext(Dispatchers.IO) {
        val link = links[linkKey(ctx, file)] ?: link(ctx, file)
        val credential = credentialFor(ctx.platform).orEmpty()
        val guestCookie = link.guestCookie
        val isGuestLink = guestCookie.isNotBlank()

        val effectiveCredential = if (isGuestLink) {
            guestCookie
        } else {
            when (ctx.platform) {
                SharePlatform.QUARK -> c.quarkAccount.refreshIfPrimary(credential)
                SharePlatform.UC -> c.ucAccount.refreshIfPrimary(credential)
                else -> credential
            }
        }

        val headers = headersFor(ctx.platform, link, credential, effectiveCredential, isGuestLink)
        val url = if (ctx.platform == SharePlatform.QUARK) {
            runCatching { QuarkCdn.fastest(link.downloadUrl, if (isGuestLink) guestCookie else effectiveCredential) }
                .getOrDefault(link.downloadUrl)
        } else {
            link.downloadUrl
        }

        val cleanupRepo = repoFor(ctx.platform)
        val cleanupCredential = credential
        c.downloadManager.enqueue(
            url = url,
            fileName = link.filename.ifBlank { file.fname },
            headers = headers,
            size = link.size,
            platform = downloadPlatform(ctx.platform),
            shareUrl = ctx.link,
            saveDir = saveDir
        ) {
            val dirFid = link.cleanupDirFid
            if (dirFid != null && cleanupCredential.isNotBlank()) {
                runCatching { cleanupRepo.cleanupTempDir(dirFid, cleanupCredential) }
            }
        }
        Unit
    }

    /**
     * 磁力 / BT 种子 / ed2k 直链入队：这三类只有 Gopeed 内核能下，
     * DownloadManager 会按 platform 把它们路由到引擎（并自动拉起引擎进程）。
     */
    suspend fun enqueueP2P(rawUrl: String, saveDir: String = "") = withContext(Dispatchers.IO) {
        val url = rawUrl.trim()
        require(url.isNotEmpty()) { "链接为空" }
        val bare = url.substringBefore('?')
        val platform = when {
            url.startsWith("magnet:", ignoreCase = true) -> DownloadPlatform.MAGNET
            url.startsWith("ed2k://", ignoreCase = true) -> DownloadPlatform.ED2K
            url.startsWith("http", ignoreCase = true) && bare.endsWith(".torrent", ignoreCase = true) ->
                DownloadPlatform.MAGNET
            url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true) ||
                url.startsWith("ftp://", ignoreCase = true) -> DownloadPlatform.GENERIC
            else -> throw IllegalArgumentException("只支持 http(s) 直链 / magnet: / ed2k:// / .torrent")
        }
        c.downloadManager.enqueue(
            url = url,
            fileName = "",
            platform = platform,
            saveDir = saveDir
        )
        Unit
    }

    private fun linkKey(ctx: ShareContext, file: ShareFile) = "${ctx.id}:${file.fid}"
    private fun headersFor(
        platform: SharePlatform,
        link: DownloadLink,
        credential: String,
        effectiveCredential: String,
        isGuestLink: Boolean
    ): Map<String, String> = when (platform) {
        SharePlatform.XUNLEI -> mapOf("User-Agent" to XunleiConstants.APP_UA)
        SharePlatform.BAIDU -> mapOf(
            "Cookie" to credential,
            "User-Agent" to BaiduConstants.UA_NETDISK
        )
        SharePlatform.C139 -> mapOf("User-Agent" to C139Constants.PC_UA)
        SharePlatform.PAN115 -> mapOf(
            "Cookie" to Pan115Constants.mergeCookies(effectiveCredential, link.guestCookie),
            "User-Agent" to Pan115Constants.CLIENT_UA,
            "Referer" to Pan115Constants.DOWNLOAD_REFERER
        )
        SharePlatform.PAN123 -> mapOf(
            "User-Agent" to Pan123Constants.WEB_UA,
            "Referer" to Pan123Constants.DOWNLOAD_REFERER
        )
        SharePlatform.GUANGYA -> mapOf(
            "User-Agent" to GuangYaConstants.WEB_UA,
            "Referer" to GuangYaConstants.DOWNLOAD_REFERER
        )
        SharePlatform.ILANZOU -> mapOf(
            "User-Agent" to ILanzouConstants.WEB_UA,
            "Referer" to ILanzouConstants.DOWNLOAD_REFERER,
            "Origin" to ILanzouConstants.DOWNLOAD_ORIGIN
        )
        SharePlatform.LANZOU -> {
            val origin = runCatching { java.net.URI(link.downloadUrl) }.getOrNull()
                ?.let { "${it.scheme}://${it.host}" } ?: "https://pan.lanzoui.com"
            mapOf(
                "User-Agent" to LanzouConstants.WEB_UA,
                "Referer" to "$origin/",
                "Cookie" to LanzouConstants.DOWN_IP_COOKIE
            )
        }
        SharePlatform.UC -> if (isGuestLink) mapOf(
            "Cookie" to link.guestCookie,
            "User-Agent" to UCConstants.GUEST_UA,
            "Sec-Ch-Ua" to UCConstants.GUEST_SEC_CH_UA,
            "Referer" to UCConstants.DOWNLOAD_REFERER,
            "Origin" to UCConstants.WEB_ORIGIN
        ) else mapOf(
            "Cookie" to credential,
            "User-Agent" to UCConstants.USER_AGENT,
            "Referer" to UCConstants.DOWNLOAD_REFERER,
            "Origin" to UCConstants.WEB_ORIGIN
        )
        else -> if (isGuestLink) mapOf(
            "Cookie" to link.guestCookie,
            "User-Agent" to QuarkConstants.API_USER_AGENT,
            "Referer" to QuarkConstants.DOWNLOAD_REFERER
        ) else mapOf(
            "Cookie" to effectiveCredential,
            "User-Agent" to QuarkConstants.API_USER_AGENT,
            "Referer" to QuarkConstants.DOWNLOAD_REFERER
        )
    }

    private suspend fun credentialFor(p: SharePlatform): String? = when (p) {
        SharePlatform.UC -> c.ucAccount.getAccount()?.cookie
        SharePlatform.XUNLEI -> c.xunleiAccount.getAccount()?.accessToken
        SharePlatform.BAIDU -> c.baiduAccount.getAccount()?.cookie
        SharePlatform.C139 -> c.c139Account.getAccount()?.cookie
        SharePlatform.PAN123 -> c.pan123Account.getAccount()?.accessToken
        SharePlatform.PAN115 -> c.pan115Account.getAccount()?.cookie
        SharePlatform.GUANGYA -> c.guangYaAccount.ensureAccessToken()
        SharePlatform.ILANZOU -> c.iLanzouAccount.getAccount()?.appToken
        SharePlatform.LANZOU -> c.lanzouAccount.getAccount()?.cookie
        SharePlatform.GITHUB -> null
        else -> c.quarkAccount.getAccount()?.cookie
    }

    private fun repoFor(p: SharePlatform): ShareResolveRepository = when (p) {
        SharePlatform.UC -> c.ucResolve
        SharePlatform.XUNLEI -> c.xunleiResolve
        SharePlatform.BAIDU -> c.baiduResolve
        SharePlatform.C139 -> c.c139Resolve
        SharePlatform.PAN123 -> c.pan123Resolve
        SharePlatform.PAN115 -> c.pan115Resolve
        SharePlatform.GUANGYA -> c.guangYaResolve
        SharePlatform.ILANZOU -> c.iLanzouResolve
        SharePlatform.LANZOU -> c.lanzouResolve
        else -> c.quarkResolve
    }

    private fun defaultDirFid(p: SharePlatform): String = when (p) {
        SharePlatform.UC -> UCConstants.DEFAULT_PDIR_FID
        SharePlatform.BAIDU -> ""
        SharePlatform.PAN115 -> Pan115Constants.ROOT_CID
        SharePlatform.C139, SharePlatform.PAN123, SharePlatform.XUNLEI -> "0"
        SharePlatform.GUANGYA, SharePlatform.ILANZOU, SharePlatform.LANZOU -> ""
        SharePlatform.GITHUB -> ""
        else -> QuarkConstants.DEFAULT_PDIR_FID
    }

    private fun supportsGuest(p: SharePlatform): Boolean = p == SharePlatform.QUARK ||
        p == SharePlatform.UC ||
        p == SharePlatform.GUANGYA ||
        p == SharePlatform.ILANZOU ||
        p == SharePlatform.LANZOU

    private fun downloadPlatform(p: SharePlatform): String = when (p) {
        SharePlatform.XUNLEI -> DownloadPlatform.XUNLEI
        SharePlatform.UC -> DownloadPlatform.UC
        SharePlatform.BAIDU -> DownloadPlatform.BAIDU
        SharePlatform.C139 -> DownloadPlatform.C139
        SharePlatform.PAN123 -> DownloadPlatform.PAN123
        SharePlatform.PAN115 -> DownloadPlatform.PAN115
        SharePlatform.GUANGYA -> DownloadPlatform.GUANGYA
        SharePlatform.ILANZOU -> DownloadPlatform.ILANZOU
        SharePlatform.LANZOU -> DownloadPlatform.LANZOU
        else -> DownloadPlatform.QUARK
    }

    fun platformName(p: SharePlatform): String = when (p) {
        SharePlatform.UC -> "UC 网盘"
        SharePlatform.XUNLEI -> "迅雷网盘"
        SharePlatform.BAIDU -> "百度网盘"
        SharePlatform.C139 -> "139 网盘"
        SharePlatform.PAN123 -> "123 云盘"
        SharePlatform.PAN115 -> "115 网盘"
        SharePlatform.GUANGYA -> "光鸭云盘"
        SharePlatform.ILANZOU -> "蓝奏云优享版"
        SharePlatform.LANZOU -> "蓝奏云"
        SharePlatform.GITHUB -> "GitHub"
        else -> "夸克网盘"
    }
}
