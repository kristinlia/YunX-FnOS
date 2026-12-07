package com.yunx.app.server

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.yunx.app.data.db.DownloadTaskEntity
import com.yunx.app.data.network.model.ShareFile
import com.yunx.app.util.Log
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 服务端 HTTP 接口。
 *
 * 只用 JDK 自带的 com.sun.net.httpserver，不引入 Web 框架 —— fnOS 上要的是一个
 * 体积小、没有额外依赖的进程，而不是另一个 Spring 应用。
 *
 * 认证：登录换 token（HttpOnly Cookie + Authorization 头都接受），token 默认 7 天过期。
 */
class HttpApi(private val container: AppContainer, private val port: Int, private val bind: String) {

    private val sessions = ConcurrentHashMap<String, Long>()
    private val tokenTtlMs = 7L * 24 * 60 * 60 * 1000

    private val random = SecureRandom()

    /**
     * 生产模式：只读调试接口（/api/debug*）默认关闭，避免把内核日志、文件路径、
     * 端口探活能力暴露给任何登录用户。需要排查问题时临时设置环境变量 YUNX_DEBUG=1 再重启。
     */
    private val debugEnabled: Boolean = System.getenv("YUNX_DEBUG")?.trim() == "1"

    private val username: String = System.getenv("YUNX_USERNAME")?.takeIf { it.isNotBlank() } ?: "admin"

    /**
     * 密码不再由进程启动时"写死"：以 `<数据目录>/credentials.json` 里的 PBKDF2 哈希为准，
     * 环境变量只是首次生成哈希的种子（安装向导填的密码）。
     */
    private val credentials: Credentials = Credentials(
        File(com.yunx.app.AppContext.dataDir, "credentials.json")
    ).also { creds ->
        val seeded = creds.seedIfMissing(resolvePassword(), username)
        if (seeded) Log.i("YunX-Server", "已初始化管理密码哈希（后续可在网页「设置 → 修改密码」里改）")
    }

    fun start() {
        val server = HttpServer.create(InetSocketAddress(bind, port), 0)
        server.executor = Executors.newFixedThreadPool(8)

        server.createContext("/") { ex -> routeSafely(ex) { handle(ex) } }

        server.start()
        Log.i("YunX-Server", "HTTP listening on $bind:$port")
    }

    // ---------------- 路由 ----------------

    /**
     * 兼容飞牛 nginx 反代前缀。直连时请求是 /api/xxx、/app.js 这种根路径；
     * 经飞牛网关注册后可能变成 /apps/<appname>/api/xxx、/app/<appname>/app.js。
     * 这里把前缀剥掉，让路由逻辑只有一套。
     */
    private fun normalizePath(raw: String): String {
        if (raw.isEmpty()) return "/"
        if (raw.startsWith("/api/")) return raw
        if (raw.endsWith("/")) return "/"
        for (marker in arrayOf("/api/", "/app.js", "/style.css", "/index.html")) {
            val i = raw.indexOf(marker)
            if (i > 0) return raw.substring(i)
        }
        return raw
    }

    private fun handle(ex: HttpExchange) {
        val path = normalizePath(ex.requestURI.path)
        val method = ex.requestMethod.uppercase()

        if (path.startsWith("/api/")) {
            if (path == "/api/login" && method == "POST") return login(ex)
            if (!authorized(ex)) return json(ex, 401, JSONObject().put("error", "未登录"))
            when {
                path == "/api/logout" && method == "POST" -> logout(ex)
                path == "/api/resolve" && method == "POST" -> resolve(ex)
                path == "/api/list" && method == "POST" -> list(ex)
                path == "/api/download" && method == "POST" -> download(ex)
                path == "/api/add" && method == "POST" -> addP2P(ex)
                path == "/api/tasks" && method == "GET" -> tasks(ex)
                path.startsWith("/api/tasks/") -> taskAction(ex, path)
                path == "/api/accounts" && method == "GET" -> accounts(ex)
                path == "/api/accounts" && method == "POST" -> addAccount(ex)
                path == "/api/accounts" && method == "DELETE" -> removeAccount(ex)
                path == "/api/settings" && method == "GET" -> settingsGet(ex)
                path == "/api/settings" && method == "POST" -> settingsSet(ex)
                path == "/api/password" && method == "POST" -> changePassword(ex)
                path == "/api/info" && method == "GET" -> info(ex)
                path == "/api/debug" && method == "GET" && debugEnabled -> debug(ex)
                path == "/api/debug/engine" && method == "GET" && debugEnabled -> debugEngine(ex)
                path == "/api/debug/engineRaw" && method == "GET" && debugEnabled -> debugEngineRaw(ex)
                path == "/api/debug/probe" && method == "GET" && debugEnabled -> debugProbe(ex)
                path == "/api/files" && method == "DELETE" -> deleteFile(ex)
                else -> json(ex, 404, JSONObject().put("error", "接口不存在"))
            }
            return
        }

        // 静态资源
        val name = when (path) {
            "/", "/index.html" -> "index.html"
            "/app.js" -> "app.js"
            "/style.css" -> "style.css"
            else -> null
        }
        if (name == null) return json(ex, 404, JSONObject().put("error", "not found"))
        val bytes = javaClass.classLoader.getResourceAsStream("web/$name")?.use { it.readBytes() }
        if (bytes == null) {
            val body = "缺少前端资源 web/$name".toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            ex.sendResponseHeaders(500, body.size.toLong())
            ex.responseBody.use { it.write(body) }
            return
        }
        val mime = when {
            name.endsWith(".html") -> "text/html; charset=utf-8"
            name.endsWith(".js") -> "application/javascript; charset=utf-8"
            else -> "text/css; charset=utf-8"
        }
        ex.responseHeaders.add("Content-Type", mime)
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    // ---------------- 各类接口 ----------------

    private fun login(ex: HttpExchange) {
        val body = readJson(ex)
        val u = body.optString("username", "")
        val p = body.optString("password", "")
        val ok = credentials.verify(u, p)
        if (!ok) {
            Log.w("YunX-Server", "登录失败 user=$u")
            return json(ex, 401, JSONObject().put("error", "用户名或密码错误"))
        }
        val token = ByteArray(24).also { random.nextBytes(it) }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
        sessions[token] = System.currentTimeMillis() + tokenTtlMs
        ex.responseHeaders.add("Set-Cookie", "yunx_token=$token; Path=/; HttpOnly; Max-Age=${tokenTtlMs / 1000}; SameSite=Lax")
        json(ex, 200, JSONObject().put("ok", true).put("token", token))
    }

    private fun logout(ex: HttpExchange) {
        cookieToken(ex)?.let { sessions.remove(it) }
        ex.responseHeaders.add("Set-Cookie", "yunx_token=; Path=/; Max-Age=0")
        json(ex, 200, JSONObject().put("ok", true))
    }

    private fun resolve(ex: HttpExchange) {
        val body = readJson(ex)
        val link = body.optString("link", "").trim()
        if (link.isEmpty()) return json(ex, 400, JSONObject().put("error", "请填写分享链接"))
        val pwd = body.optString("pwd", "").takeIf { it.isNotBlank() }
        runBlocking {
            try {
                val ctx = container.resolveService.resolve(link, pwd)
                val files = container.resolveService.listFiles(ctx, null)
                lastFiles[ctx.id] = files
                json(ex, 200, JSONObject()
                    .put("id", ctx.id)
                    .put("platform", ctx.platform.name)
                    .put("platformName", container.resolveService.platformName(ctx.platform))
                    .put("title", ctx.session.title)
                    .put("files", filesJson(files))
                    .put("dirFid", ""))
            } catch (e: Exception) {
                Log.w("YunX-Server", "resolve failed: ${e.message}")
                json(ex, 200, JSONObject().put("error", e.message ?: "解析失败"))
            }
        }
    }

    private fun list(ex: HttpExchange) {
        val body = readJson(ex)
        val ctx = container.resolveService.share(body.optString("id", ""))
            ?: return json(ex, 400, JSONObject().put("error", "会话已失效，请重新解析"))
        runBlocking {
            try {
                val files = container.resolveService.listFiles(ctx, body.optString("dirFid", ""))
                lastFiles[ctx.id] = files
                json(ex, 200, JSONObject().put("files", filesJson(files)).put("dirFid", body.optString("dirFid", "")))
            } catch (e: Exception) {
                json(ex, 200, JSONObject().put("error", e.message ?: "获取文件列表失败"))
            }
        }
    }

    private fun download(ex: HttpExchange) {
        val body = readJson(ex)
        val ctx = container.resolveService.share(body.optString("id", ""))
            ?: return json(ex, 400, JSONObject().put("error", "会话已失效，请重新解析"))
        val fid = body.optString("fid", "")
        val file = lastFiles[ctx.id]?.firstOrNull { it.fid == fid }
            ?: return json(ex, 400, JSONObject().put("error", "文件不存在，请重新列目录"))
        val saveDir = body.optString("saveDir", "")
        runBlocking {
            try {
                container.resolveService.enqueue(ctx, file, saveDir)
                json(ex, 200, JSONObject().put("ok", true))
            } catch (e: Exception) {
                Log.w("YunX-Server", "download failed: ${e.message}")
                json(ex, 200, JSONObject().put("error", e.message ?: "下载启动失败"))
            }
        }
    }

    private val lastFiles = ConcurrentHashMap<String, List<ShareFile>>()

    /** 直接添加 P2P 任务：magnet: / ed2k:// / .torrent 直链 */
    private fun addP2P(ex: HttpExchange) {
        val body = readJson(ex)
        val url = body.optString("url", "")
        val saveDir = body.optString("saveDir", "")
        runBlocking {
            try {
                container.resolveService.enqueueP2P(url, saveDir)
                json(ex, 200, JSONObject().put("ok", true))
            } catch (e: Exception) {
                Log.w("YunX-Server", "add p2p failed: ${e.message}")
                json(ex, 200, JSONObject().put("error", e.message ?: "添加失败"))
            }
        }
    }

    private fun tasks(ex: HttpExchange) {
        val list = runBlocking { container.downloadManager.tasks.first() }
        val stats = container.downloadManager.stats.value
        val arr = JSONArray()
        list.forEach { t ->
            val s = stats[t.id]
            arr.put(JSONObject()
                .put("id", t.id)
                .put("fileName", t.fileName)
                .put("totalSize", t.totalSize)
                .put("downloadedSize", t.downloadedSize)
                .put("status", t.status)
                .put("statusText", statusText(t.status))
                .put("errorMsg", t.errorMsg)
                .put("savePath", t.savePath)
                .put("platform", t.platform)
                .put("speed", s?.speed ?: 0L)
                .put("remainMillis", s?.remainMillis ?: -1L)
                .put("chunkCount", s?.chunkCount ?: 0)
                .put("engineTaskId", t.engineTaskId))
        }
        json(ex, 200, JSONObject().put("tasks", arr).put("downloadDir", ServerBootstrap.downloadDir().absolutePath))
    }

    private fun taskAction(ex: HttpExchange, path: String) {
        // /api/tasks/{id}/pause | resume | delete
        val parts = path.removePrefix("/api/tasks/").split("/")
        val id = parts.firstOrNull()?.toLongOrNull() ?: return json(ex, 400, JSONObject().put("error", "任务不存在"))
        val action = parts.getOrNull(1) ?: "delete"
        if (ex.requestMethod.uppercase() == "DELETE") {
            container.downloadManager.remove(id, deleteLocal = ex.requestURI.query?.contains("deleteLocal=true") == true)
            return json(ex, 200, JSONObject().put("ok", true))
        }
        when (action) {
            "pause" -> container.downloadManager.pause(id)
            "resume" -> container.downloadManager.start(id)
            "retry" -> runBlocking { container.downloadManager.redownload(id) }
            else -> return json(ex, 404, JSONObject().put("error", "未知操作"))
        }
        json(ex, 200, JSONObject().put("ok", true))
    }

    private fun accounts(ex: HttpExchange) {
        val arr = JSONArray()
        val platforms = listOf(
            "quark" to "夸克网盘", "uc" to "UC 网盘", "xunlei" to "迅雷网盘",
            "baidu" to "百度网盘", "c139" to "139 网盘", "pan123" to "123 云盘",
            "pan115" to "115 网盘", "guangya" to "光鸭云盘",
            "ilanzou" to "蓝奏云优享版", "lanzou" to "蓝奏云"
        )
        runBlocking {
            platforms.forEach { (key, label) ->
                val logged = try {
                    when (key) {
                        "quark" -> container.quarkAccount.getAccount() != null
                        "uc" -> container.ucAccount.getAccount() != null
                        "xunlei" -> container.xunleiAccount.getAccount() != null
                        "baidu" -> container.baiduAccount.getAccount() != null
                        "c139" -> container.c139Account.getAccount() != null
                        "pan123" -> container.pan123Account.getAccount() != null
                        "pan115" -> container.pan115Account.getAccount() != null
                        "guangya" -> container.guangYaAccount.getAccount() != null
                        "ilanzou" -> container.iLanzouAccount.getAccount() != null
                        else -> container.lanzouAccount.getAccount() != null
                    }
                } catch (e: Exception) {
                    false
                }
                arr.put(JSONObject().put("key", key).put("name", label).put("logged", logged))
            }
        }
        json(ex, 200, JSONObject().put("accounts", arr))
    }

    private fun addAccount(ex: HttpExchange) {
        val body = readJson(ex)
        val platform = body.optString("platform", "")
        val credential = body.optString("credential", "").trim()
        if (credential.isEmpty()) return json(ex, 400, JSONObject().put("error", "请填写 Cookie 或 Token"))
        runBlocking {
            val ok = try {
                when (platform) {
                    "quark" -> container.quarkAccount.saveQuarkAccount(credential, newAccount = true)
                    "uc" -> container.ucAccount.saveUCAccount(credential, newAccount = true)
                    "xunlei" -> container.xunleiAccount.saveWebCredential(credential, newAccount = true)
                    "baidu" -> container.baiduAccount.saveBaiduAccount(credential, newAccount = true)
                    "c139" -> container.c139Account.saveC139Account(credential, newAccount = true)
                    "pan115" -> container.pan115Account.saveCookie(credential, newAccount = true)
                    "lanzou" -> container.lanzouAccount.saveCookie(credential, newAccount = true)
                    else -> throw IllegalStateException("该平台暂不支持网页端添加凭证，请用桌面版登录后迁移数据库")
                }
            } catch (e: Exception) {
                return@runBlocking e.message ?: "保存失败"
            }
            if (ok == true) json(ex, 200, JSONObject().put("ok", true))
            else json(ex, 200, JSONObject().put("error", "凭证无效或保存失败：$ok"))
        }
    }

    private fun removeAccount(ex: HttpExchange) {
        val platform = readJson(ex).optString("platform", "")
        runBlocking {
            when (platform) {
                "quark" -> container.quarkAccount.logoutQuark()
                "uc" -> container.ucAccount.logoutUC()
                "baidu" -> container.baiduAccount.logoutBaidu()
                "c139" -> container.c139Account.logoutC139()
                else -> Unit
            }
        }
        json(ex, 200, JSONObject().put("ok", true))
    }

    private fun settingsGet(ex: HttpExchange) {
        val dl = ServerBootstrap.downloadDir()
        dl.mkdirs()
        json(ex, 200, JSONObject()
            .put("downloadDir", dl.absolutePath)
            .put("downloadDirWritable", dl.canWrite())
            .put("defaultDownloadDir", File(com.yunx.app.AppContext.dataDir, "downloads").absolutePath)
            .put("dataDir", com.yunx.app.AppContext.dataDir.absolutePath)
            .put("username", credentials.username(username))
            .put("maxConcurrent", container.settings.maxConcurrentDownloads)
            .put("speedLimit", container.settings.downloadSpeedLimit))
    }

    /**
     * 保存设置：下载目录可改成任意**应用能写**的绝对路径。
     *
     * 应用默认以 package 账号运行，用户目录（如 /vol1/1000/xxx）通常不归它所有，
     * 所以这里必须实测写入，而不是只看 canWrite 的缓存标志；失败时把「怎么授权」写清楚。
     */
    private fun settingsSet(ex: HttpExchange) {
        val body = readJson(ex)
        if (body.optBoolean("resetDownloadDir", false)) {
            container.settings.downloadDirUri = null
            Log.i("YunX-Server", "下载目录已恢复默认")
        }
        body.optString("downloadDir", "").takeIf { it.isNotBlank() }?.let { raw ->
            val dir = File(raw.trim())
            if (!dir.isAbsolute) return json(ex, 400, JSONObject().put("error", "必须是绝对路径，例如 /vol1/1000/yunx-data/downloads"))
            if (dir.isFile) return json(ex, 400, JSONObject().put("error", "这个路径是文件，不是目录：${dir.absolutePath}"))
            if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                return json(ex, 400, JSONObject().put(
                    "error",
                    "目录无法创建：${dir.absolutePath}；上级目录不可写。请先在飞牛「文件管理」里建好该目录，并把它授权给应用账号 yunx-native"
                ))
            }
            val probe = File(dir, ".yunx-write-test")
            val fail = runCatching {
                probe.writeText("ok")
                probe.delete()
            }.exceptionOrNull()
            if (fail != null) {
                return json(ex, 400, JSONObject().put(
                    "error",
                    "目录不可写：${dir.absolutePath}（${fail.message ?: "权限不足"}）。" +
                        "请先到飞牛「应用中心 → 云析 YunX → 设置 → 授权目录」把这个目录授权给应用，再回来保存。"
                ))
            }
            container.settings.downloadDirUri = dir.absolutePath
            Log.i("YunX-Server", "下载目录已改为 ${dir.absolutePath}")
        }
        body.optInt("maxConcurrent", -1).takeIf { it > 0 }?.let { container.settings.maxConcurrentDownloads = it }
        body.optLong("speedLimit", -1).takeIf { it >= 0 }?.let { container.settings.downloadSpeedLimit = it }
        json(ex, 200, JSONObject()
            .put("ok", true)
            .put("downloadDir", ServerBootstrap.downloadDir().absolutePath))
    }

    /** 修改管理密码：校验原密码 → 写入新的 PBKDF2 哈希 → 清掉所有会话强制重新登录 */
    private fun changePassword(ex: HttpExchange) {
        val body = readJson(ex)
        val old = body.optString("oldPassword", "")
        val new = body.optString("newPassword", "")
        val err = credentials.change(old, new)
        if (err != null) return json(ex, 400, JSONObject().put("error", err))
        sessions.clear()
        ex.responseHeaders.add("Set-Cookie", "yunx_token=; Path=/; Max-Age=0")
        Log.i("YunX-Server", "管理密码已修改，所有会话已失效")
        json(ex, 200, JSONObject().put("ok", true))
    }

    private fun info(ex: HttpExchange) {
        json(ex, 200, JSONObject()
            .put("name", "云析 YunX")
            .put("version", System.getenv("YUNX_VERSION") ?: "1.0.4")
            .put("developer", System.getenv("YUNX_DEVELOPER") ?: "kris-Li")
            .put("dataDir", com.yunx.app.AppContext.dataDir.absolutePath)
            .put("downloadDir", ServerBootstrap.downloadDir().absolutePath))
    }

    private fun debug(ex: HttpExchange) {
        val data = com.yunx.app.AppContext.dataDir
        val dl = ServerBootstrap.downloadDir()
        data.mkdirs(); dl.mkdirs()
        val files = JSONArray()
        dl.listFiles()?.take(50)?.forEach { f ->
            files.put(JSONObject().put("name", f.name).put("size", f.length()))
        }
        val logFile = File(System.getenv("YUNX_LOG") ?: "/tmp/yunx-native.log")
        val tail = if (logFile.exists()) logFile.readLines().takeLast(80).joinToString("\n") else "(no log)"
        val gpLog = File(com.yunx.app.data.gopeed.GopeedEngine.engineDir(), "gopeed.log")
        val gpLines = if (gpLog.exists()) gpLog.readLines() else emptyList()
        val gpTail = gpLines.takeLast(60).joinToString("\n")
        val gpCrash = gpLines.filterIndexed { i, l ->
            l.startsWith("panic") || l.startsWith("fatal error")
        }.take(6).joinToString("\n")
        json(ex, 200, JSONObject()
            .put("dataDir", data.absolutePath).put("dataFree", data.usableSpace)
            .put("downloadDir", dl.absolutePath).put("downloadFree", dl.usableSpace)
            .put("downloadWritable", dl.canWrite())
            .put("gopeedInstalled", com.yunx.app.data.gopeed.GopeedEngine.isInstalled())
            .put("gopeedExe", com.yunx.app.data.gopeed.GopeedEngine.exeFile().absolutePath)
            .put("gopeedExecutable", com.yunx.app.data.gopeed.GopeedEngine.exeFile().canExecute())
            .put("gopeedSize", com.yunx.app.data.gopeed.GopeedEngine.kernelSize())
            .put("gopeedState", com.yunx.app.data.gopeed.GopeedEngine.state.value.name)
            .put("gopeedPort", com.yunx.app.data.gopeed.GopeedEngine.port)
            .put("gopeedEd2kInstalled", com.yunx.app.data.gopeed.GopeedEngine.isEd2kInstalled())
            .put("gopeedEd2kSize", com.yunx.app.data.gopeed.GopeedEngine.ed2kKernelSize())
            .put("gopeedEd2kPort", com.yunx.app.data.gopeed.GopeedEngine.ed2kPort)
            .put("gopeedEd2kLog", runCatching {
                val f = File(com.yunx.app.data.gopeed.GopeedEngine.engineDir(), "gopeed-ed2k.log")
                if (f.exists()) f.readLines().takeLast(400).joinToString("\n") else ""
            }.getOrDefault(""))
            // 上一次运行的结尾：崩溃现场（panic / SIGSEGV / OOM）就在这里，日志已被滚动到 .prev
            .put("gopeedEd2kLogPrev", runCatching {
                val f = File(com.yunx.app.data.gopeed.GopeedEngine.engineDir(), "gopeed-ed2k.log.prev")
                if (f.exists()) f.readLines().takeLast(1200).joinToString("\n") else ""
            }.getOrDefault(""))
            .put("gopeedLogPrev", runCatching {
                val f = File(com.yunx.app.data.gopeed.GopeedEngine.engineDir(), "gopeed.log.prev")
                if (f.exists()) f.readLines().takeLast(120).joinToString("\n") else ""
            }.getOrDefault(""))
            .put("gopeedLastError", com.yunx.app.data.gopeed.GopeedEngine.lastError ?: "")
            .put("engineLastExit", com.yunx.app.data.gopeed.GopeedEngine.lastExitSnapshot())
            .put("gopeedProc", runCatching {
                com.yunx.app.data.gopeed.GopeedEngine.processSnapshot()
            }.getOrDefault(""))
            .put("gopeedLog", gpTail)
            .put("gopeedCrash", gpCrash)
            .put("files", files)
            .put("log", tail))
    }

    /**
     * 引擎侧原始视图（排查用）：把两个内核 `/api/v1/info`、`/api/v1/tasks` 的原话透出来，
     * 再附上应用自己记的「本地任务 id → 引擎任务 ID」映射，一眼能看出任务到底落在哪个实例、
     * 引擎认不认这个 id、状态是 pause 还是 running。
     *
     * 只读，不做任何改写；只在已登录后可用。
     */
    private fun debugEngine(ex: HttpExchange) {
        val gp = com.yunx.app.data.gopeed.GopeedEngine
        val obj = JSONObject()
            .put("mainPort", gp.port)
            .put("ed2kPort", gp.ed2kPort)
            .put("ed2kState", gp.state.value.name)
            .put("mainInfo", gp.debugRaw("main", "/api/v1/info"))
            .put("ed2kInfo", gp.debugRaw("ed2k", "/api/v1/info"))
            .put("mainTasks", gp.debugRaw("main", "/api/v1/tasks"))
            .put("ed2kTasks", gp.debugRaw("ed2k", "/api/v1/tasks"))
        val map = JSONObject()
        container.downloadManager.engineTaskIdSnapshot().forEach { (k, v) -> map.put(k.toString(), v) }
        obj.put("engineTaskIds", map)
        json(ex, 200, obj)
    }

    /**
     * 引擎原始只读透传：/api/debug/engineRaw?inst=ed2k&path=/api/v1/tasks/{id}/stats
     * 用来排「速度慢 / 没源」这类问题，可直接拿到内核自己的 stats（peers、速率、state）。
     * 只允许 GET 且只转发到本机 127.0.0.1 的引擎端口，path 必须以 /api/v1/ 开头。
     */
    private fun debugEngineRaw(ex: HttpExchange) {
        val inst = queryParam(ex, "inst")?.trim().orEmpty().ifBlank { "ed2k" }
        val p = queryParam(ex, "path")?.trim().orEmpty()
        if (!p.startsWith("/api/v1/")) {
            json(ex, 400, JSONObject().put("error", "path 必须以 /api/v1/ 开头")); return
        }
        val raw = com.yunx.app.data.gopeed.GopeedEngine.debugRaw(inst, p)
        json(ex, 200, JSONObject().put("inst", inst).put("path", p).put("raw", raw))
    }

    /**
     * 本机端口探活：/api/debug/probe?port=4662&host=127.0.0.1
     * 用于确认 ed2k 内核的 HighID 监听端口是否真的在监听（LAN/路由器映射前的前置校验）。
     */
    private fun debugProbe(ex: HttpExchange) {
        val host = queryParam(ex, "host")?.trim().orEmpty().ifBlank { "127.0.0.1" }
        val port = queryParam(ex, "port")?.trim()?.toIntOrNull()
        if (port == null || port !in 1..65535) {
            json(ex, 400, JSONObject().put("error", "port 非法")); return
        }
        val started = System.currentTimeMillis()
        val ok = runCatching {
            java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), 2000) }
            true
        }.getOrDefault(false)
        json(ex, 200, JSONObject().put("host", host).put("port", port)
            .put("open", ok).put("costMs", System.currentTimeMillis() - started))
    }

    private fun deleteFile(ex: HttpExchange) {
        val name = queryParam(ex, "name")?.trim().orEmpty()
        if (name.isBlank()) { json(ex, 400, JSONObject().put("error", "缺少 name 参数")); return }
        if (name.contains("/") || name.contains("\\") || name == "." || name == "..") {
            json(ex, 400, JSONObject().put("error", "名称不合法")); return
        }
        val target = File(ServerBootstrap.downloadDir(), name).canonicalFile
        val root = ServerBootstrap.downloadDir().canonicalFile
        if (!target.path.startsWith(root.path + File.separator)) {
            json(ex, 400, JSONObject().put("error", "越界")); return
        }
        if (!target.exists()) { json(ex, 404, JSONObject().put("error", "文件不存在")); return }
        val freed = if (target.isDirectory) dirSize(target) else target.length()
        val ok = target.deleteRecursively()
        json(ex, if (ok) 200 else 500, JSONObject().put("ok", ok).put("freed", freed))
    }

    private fun dirSize(dir: File): Long =
        dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    // ---------------- 工具 ----------------

    private fun statusText(s: Int): String = when (s) {
        DownloadTaskEntity.STATUS_PENDING -> "等待中"
        DownloadTaskEntity.STATUS_DOWNLOADING -> "下载中"
        DownloadTaskEntity.STATUS_PAUSED -> "已暂停"
        DownloadTaskEntity.STATUS_COMPLETED -> "已完成"
        DownloadTaskEntity.STATUS_FAILED -> "失败"
        else -> "未知"
    }

    private fun filesJson(files: List<ShareFile>): JSONArray {
        val arr = JSONArray()
        files.forEach { f ->
            arr.put(JSONObject()
                .put("fid", f.fid)
                .put("name", f.fname)
                .put("size", f.fsize)
                .put("isDir", f.isdir))
        }
        return arr
    }

    private fun authorized(ex: HttpExchange): Boolean {
        val token = cookieToken(ex) ?: ex.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")?.trim()
        if (token.isNullOrBlank()) return false
        val expire = sessions[token] ?: return false
        if (expire < System.currentTimeMillis()) {
            sessions.remove(token)
            return false
        }
        return true
    }

    private fun cookieToken(ex: HttpExchange): String? =
        ex.requestHeaders.getFirst("Cookie")
            ?.split(";")
            ?.map { it.trim() }
            ?.firstOrNull { it.startsWith("yunx_token=") }
            ?.substringAfter("=")

    private fun readJson(ex: HttpExchange): JSONObject {
        val text = ex.requestBody.use { it.readBytes().toString(Charsets.UTF_8) }
        return runCatching { JSONObject(text.ifBlank { "{}" }) }.getOrDefault(JSONObject())
    }

    private fun routeSafely(ex: HttpExchange, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.e("YunX-Server", "request failed: ${e.message}", e)
            runCatching { json(ex, 500, JSONObject().put("error", e.message ?: "服务器内部错误")) }
        } finally {
            runCatching { ex.close() }
        }
    }

    private fun queryParam(ex: HttpExchange, key: String): String? {
        val raw = ex.requestURI.rawQuery ?: return null
        return raw.split("&").mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null else {
                val k = java.net.URLDecoder.decode(part.substring(0, idx), "UTF-8")
                val v = java.net.URLDecoder.decode(part.substring(idx + 1), "UTF-8")
                if (k == key) v else null
            }
        }.firstOrNull()
    }

    private fun json(ex: HttpExchange, code: Int, obj: JSONObject) {        val bytes = obj.toString().toByteArray(Charsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun resolvePassword(): String {
        val env = System.getenv("YUNX_PASSWORD")
        if (!env.isNullOrBlank()) return env
        val file = File(com.yunx.app.AppContext.dataDir, "initial-password.txt")
        if (file.isFile) {
            val saved = file.readText().trim()
            if (saved.isNotEmpty()) return saved
        }
        val pwd = (1..12).map { "abcdefghijkmnpqrstuvwxyz23456789"[random.nextInt(32)] }.joinToString("")
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(pwd)
        }
        Log.w("YunX-Server", "未设置 YUNX_PASSWORD，已生成随机密码：$pwd（保存在 ${file.absolutePath}）")
        return pwd
    }
}
