package com.yunx.app.server

import com.yunx.app.data.db.AppDatabase
import com.yunx.app.data.download.ChunkDownloader
import com.yunx.app.data.download.DownloadManager
import com.yunx.app.data.network.BaiduApi
import com.yunx.app.data.network.C139Api
import com.yunx.app.data.network.GuangYaApi
import com.yunx.app.data.network.HttpClients
import com.yunx.app.data.network.ILanzouApi
import com.yunx.app.data.network.LanzouApi
import com.yunx.app.data.network.Pan115Api
import com.yunx.app.data.network.Pan123Api
import com.yunx.app.data.network.QuarkApi
import com.yunx.app.data.network.UCApi
import com.yunx.app.data.network.XunleiApi
import com.yunx.app.data.prefs.SettingsRepository
import com.yunx.app.data.repository.BaiduAccountRepository
import com.yunx.app.data.repository.BaiduResolveRepository
import com.yunx.app.data.repository.C139AccountRepository
import com.yunx.app.data.repository.C139ResolveRepository
import com.yunx.app.data.repository.GuangYaAccountRepository
import com.yunx.app.data.repository.GuangYaResolveRepository
import com.yunx.app.data.repository.ILanzouAccountRepository
import com.yunx.app.data.repository.ILanzouResolveRepository
import com.yunx.app.data.repository.LanzouAccountRepository
import com.yunx.app.data.repository.LanzouResolveRepository
import com.yunx.app.data.repository.Pan115AccountRepository
import com.yunx.app.data.repository.Pan115ResolveRepository
import com.yunx.app.data.repository.Pan123AccountRepository
import com.yunx.app.data.repository.Pan123ResolveRepository
import com.yunx.app.data.repository.QuarkAccountRepository
import com.yunx.app.data.repository.QuarkResolveRepository
import com.yunx.app.data.repository.UCAccountRepository
import com.yunx.app.data.repository.UCResolveRepository
import com.yunx.app.data.repository.XunleiAccountRepository
import com.yunx.app.data.repository.XunleiResolveRepository

/**
 * 服务端的依赖装配：与桌面版 MainScreen 里的装配一一对应，只是去掉了 UI 相关的部分。
 *
 * 所有对象都是进程级单例（下载任务、账号缓存都要跨请求复用）。
 */
object AppContainer {

    val db: AppDatabase by lazy { AppDatabase.get() }
    val settings: SettingsRepository by lazy { SettingsRepository() }

    // ---- 各平台 API（构造参数全都有默认值，默认走 HttpClients 的共享 OkHttpClient）----
    val quarkApi: QuarkApi by lazy { QuarkApi() }
    val ucApi: UCApi by lazy { UCApi() }
    val xunleiApi: XunleiApi by lazy { XunleiApi() }
    val baiduApi: BaiduApi by lazy { BaiduApi() }
    val c139Api: C139Api by lazy { C139Api() }
    val pan123Api: Pan123Api by lazy { Pan123Api() }
    val pan115Api: Pan115Api by lazy { Pan115Api() }
    val guangYaApi: GuangYaApi by lazy { GuangYaApi() }
    val iLanzouApi: ILanzouApi by lazy { ILanzouApi() }
    val lanzouApi: LanzouApi by lazy { LanzouApi() }

    // ---- 账号仓库 ----
    val quarkAccount: QuarkAccountRepository by lazy { QuarkAccountRepository(db.quarkAccountDao(), quarkApi) }
    val ucAccount: UCAccountRepository by lazy { UCAccountRepository(db.ucAccountDao(), ucApi) }
    val xunleiAccount: XunleiAccountRepository by lazy { XunleiAccountRepository(db.xunleiAccountDao(), xunleiApi) }
    val baiduAccount: BaiduAccountRepository by lazy { BaiduAccountRepository(db.baiduAccountDao(), baiduApi) }
    val c139Account: C139AccountRepository by lazy { C139AccountRepository(db.c139AccountDao()) }
    val pan123Account: Pan123AccountRepository by lazy { Pan123AccountRepository(db.pan123AccountDao(), pan123Api) }
    val pan115Account: Pan115AccountRepository by lazy { Pan115AccountRepository(db.pan115AccountDao(), pan115Api) }
    val guangYaAccount: GuangYaAccountRepository by lazy { GuangYaAccountRepository(db.guangyaAccountDao(), guangYaApi) }
    val iLanzouAccount: ILanzouAccountRepository by lazy { ILanzouAccountRepository(db.ilanzouAccountDao(), iLanzouApi) }
    val lanzouAccount: LanzouAccountRepository by lazy { LanzouAccountRepository(db.lanzouAccountDao(), lanzouApi) }

    // ---- 解析仓库 ----
    val quarkResolve: QuarkResolveRepository by lazy { QuarkResolveRepository(quarkApi) }
    val ucResolve: UCResolveRepository by lazy { UCResolveRepository(ucApi) }
    val xunleiResolve: XunleiResolveRepository by lazy {
        XunleiResolveRepository(
            api = xunleiApi,
            accountProvider = { xunleiAccount.getAccount()?.accessToken },
            deviceIdProvider = { xunleiAccount.getAccount()?.deviceId },
            captchaProvider = { xunleiAccount.getAccount()?.captchaToken }
        )
    }
    val baiduResolve: BaiduResolveRepository by lazy { BaiduResolveRepository(baiduApi) }
    val c139Resolve: C139ResolveRepository by lazy { C139ResolveRepository(c139Api) }
    val pan123Resolve: Pan123ResolveRepository by lazy {
        Pan123ResolveRepository(pan123Api, tokenProvider = { pan123Account.getAccount()?.accessToken })
    }
    val pan115Resolve: Pan115ResolveRepository by lazy { Pan115ResolveRepository(pan115Api) }
    val guangYaResolve: GuangYaResolveRepository by lazy {
        GuangYaResolveRepository(guangYaApi, tokenProvider = { guangYaAccount.ensureAccessToken() })
    }
    val iLanzouResolve: ILanzouResolveRepository by lazy { ILanzouResolveRepository(iLanzouApi, iLanzouAccount) }
    val lanzouResolve: LanzouResolveRepository by lazy { LanzouResolveRepository(lanzouApi) }

    // ---- 下载器 ----
    val downloader: ChunkDownloader by lazy { ChunkDownloader { HttpClients.downloadClient() } }

    val downloadManager: DownloadManager by lazy {
        DownloadManager(
            dao = db.downloadTaskDao(),
            downloader = downloader,
            threadProvider = { platform -> settings.downloadThreadsFor(platform) },
            saveDirProvider = { ServerBootstrap.downloadDir().absolutePath },
            concurrencyProvider = { settings.maxConcurrentDownloads },
            speedLimitProvider = { settings.downloadSpeedLimit },
            retryCountProvider = { settings.downloadRetryCount },
            keepAwakeProvider = { false },
            showSpeedProvider = { false },
            directWriteSingleProvider = { settings.directWriteSingleThread },
            directWriteMultiProvider = { settings.directWriteMultiThread },
            // P2P（磁力 / BT / ed2k）只能交给 Gopeed：内核随 FPK 一起装在 <data>/gopeed/bin 下
            engineEnabledProvider = { true }
        )
    }

    val resolveService: ResolveService by lazy { ResolveService(this) }
}
