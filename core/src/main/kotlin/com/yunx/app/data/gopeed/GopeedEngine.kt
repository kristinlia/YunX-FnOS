package com.yunx.app.data.gopeed

import com.yunx.app.AppContext
import com.yunx.app.data.download.DownloadPlatform
import com.yunx.app.data.prefs.SettingsRepository
import com.yunx.app.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * 内置 Gopeed 下载引擎（**外部 exe 子进程** 版）。
 *
 * 与上游 Android 版的根本差异：上游把 gomobile 编译出的 `libgojni.so` 用 `System.load` 装进本进程、
 * 配 `apiEnable=false` 走进程内 `rest.Dispatch`；桌面没有 Windows 版内核库，改为把官方
 * `gopeed-web-<ver>-windows-amd64.zip` 里的 `gopeed.exe` 作为**子进程**拉起，走它的本地 HTTP API。
 * 因此 REST 契约（路径 / 请求体 / 响应信封 `{code,msg,data}` / 状态枚举）与上游完全一致。
 *
 * 进程约定：
 * - 只监听 `127.0.0.1`（随机空闲端口），**不设 `-p` 密码** ⇒ 服务端不启用 Web 鉴权、也无需 apiToken；
 * - 内核与存储（bolt）落在应用数据目录 `<dataDir>/gopeed/` 下，不污染安装目录；
 *   ★ 启动参数只认 gopeed 服务端真实存在的开关（`-A/-P/-u/-p/-T/-d/-w/-c`，见上游 `cmd/web/flags.go`）——
 *   传不存在的参数会让 gopeed 打印 usage 后立刻退出（引擎永远起不来），所以这里只传 `-A/-P/-d`；
 * - JDK 17 在 Windows 上默认以 `CREATE_NO_WINDOW` 创建子进程（仅显式继承 stdio 时才清除），
 *   所以不会冒出控制台黑窗；stdout/stderr 重定向到日志文件，避免管道写满卡死子进程。
 *
 * 线程约定：[start] / [stop] / [createTask] / [taskStatus] 等全部**阻塞**，必须在 IO 线程调用。
 */
object GopeedEngine {

    /** 引擎状态：未导入内核 / 已导入未运行 / 运行中 */
    enum class State { NOT_INSTALLED, INSTALLED, RUNNING }

    /** 计划任务状态：与 Gopeed `TaskRuntimeStatus.status` 取值一一对应 */
    object TaskStatus {
        const val READY = "ready"
        const val RUNNING = "running"
        const val WAIT = "wait"
        const val PAUSE = "pause"
        const val ERROR = "error"
        const val DONE = "done"
    }

    /** 任务状态快照 */
    data class TaskView(
        val id: String,
        val status: String,
        val downloaded: Long,
        val total: Long,
        val speed: Long
    )

    private const val TAG = "GopeedEngine"
    private const val DIR_NAME = "gopeed"
    private const val EXE_NAME = "gopeed.exe"

    /**
     * ed2k 专用内核文件名。
     *
     * ★ 为什么要有第二个内核：Gopeed 只有 1.9.3 及以上才注册了 ed2k 协议，但 **1.9.3 的 BT 实现会崩**
     *   （实测：一加种子任务内核整片 fatal，goroutine 全卡在 `net/http.(*Transport).dialConn`；
     *   官方 1.9.3 与本项目打过 UPnP 补丁的自编译版表现一致，1.9.2 / 1.8.1 均正常）。
     *   于是拆成两个子进程：主引擎（BT / 磁力 / HTTP 直链）跑 1.9.2，
     *   ed2k 引擎跑 1.9.3 且启动时禁用 UPnP（goed2k 的 upnp.discover 在本机会 panic）。
     *   两者独立存活：ed2k 侧出问题不会把 BT 侧带走，反之亦然。
     */
    private const val ED2K_EXE_NAME = "gopeed-ed2k.exe"
    private const val BIN_DIR_NAME = "bin"

    /** 引擎实例：一套内核 + 一份存储 + 一个端口（BT/HTTP 与 ed2k 各一套） */
    private enum class Instance(val key: String, val exeName: String, val storageName: String, val logName: String, val pidName: String) {
        MAIN("main", EXE_NAME, "storage", "gopeed.log", "engine.pid"),
        ED2K("ed2k", ED2K_EXE_NAME, "storage-ed2k", "gopeed-ed2k.log", "engine-ed2k.pid");

        /** 供日志/接口展示用的名字 */
        val label: String get() = if (this == MAIN) "主引擎" else "ed2k 引擎"
    }

    /** 引擎 HTTP 协议的默认 UA（与 gopeed 自带默认一致）：任务未自带 UA 时使用，避免空 UA 被 CDN 限速 */
    private const val DEFAULT_HTTP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/116.0.0.0 Safari/537.36"

    /** 启动后等待 HTTP API 就绪的上限（毫秒）；冷启动解压/建库一般 1-3 秒 */
    private const val READY_TIMEOUT_MS = 20_000L

    /**
     * ed2k 内核的就绪上限（毫秒）。
     *
     * 1.9.3 的 ed2k 要在启动阶段做协议初始化（读服务器列表、重建 nodes.dat），
     * 冷启动实测 10-30 秒；用主引擎的 20 秒会把它误判成「启动超时」，
     * 随后被强杀 → 又留一份半开的 bolt 锁，越重试越起不来。
     */
    private const val ED2K_READY_TIMEOUT_MS = 60_000L

    /** 停止时等待进程自行退出的上限（毫秒），超时强杀 */
    private const val STOP_TIMEOUT_MS = 3_000L

    private val _state = MutableStateFlow(State.NOT_INSTALLED)
    val state: StateFlow<State> = _state.asStateFlow()

    /** 最近一次失败原因（引擎/子进程原文），供引擎页原样展示便于排查 */
    @Volatile
    var lastError: String? = null
        private set

    /** 主引擎（BT / 磁力 / HTTP）HTTP API 端口；未运行时为 0 */
    @Volatile
    var port: Int = 0
        private set

    /** ed2k 引擎端口；未运行时为 0 */
    @Volatile
    var ed2kPort: Int = 0
        private set

    /** 各实例的进程句柄 */
    @Volatile
    private var process: Process? = null
    @Volatile
    private var ed2kProcess: Process? = null

    /** 最近一次 [start] 的下载目录：实例崩溃自愈重启时需要，避免把任务落到别的盘 */
    @Volatile
    private var lastDownloadDir: File? = null

    /** ed2k 启动互斥：启动线程与请求自愈可能同时触发，避免两个进程抢同一份 bolt 锁 */
    private val ed2kLock = Any()

    /** 引擎任务 id → 所属实例（重启后为空，靠 [portForTask] 探测补回） */
    private val taskInsts = java.util.concurrent.ConcurrentHashMap<String, Instance>()

    /** 各实例最近一次「发现已退出」时的退出码：143=SIGTERM、137=SIGKILL(多为 OOM)、0=自己退的 */
    private val lastExitCode = java.util.concurrent.ConcurrentHashMap<Instance, Int>()

    /** 调试用：读某个实例最近一次退出码与观测时间（-1 表示没观测到） */
    fun lastExitSnapshot(): String = Instance.values().joinToString(" ") { inst ->
        val code = lastExitCode[inst] ?: -1
        "${inst.key}=$code"
    }

    /** 记录退出码（在清理句柄前调用），便于区分「被杀」还是「自杀」 */
    private fun noteExit(inst: Instance) {
        val p = processOf(inst) ?: return
        if (p.isAlive) return
        val code = runCatching { p.exitValue() }.getOrNull() ?: return
        lastExitCode[inst] = code
        Log.w(TAG, "${inst.label}进程已退出：exitCode=$code（143=SIGTERM, 137=SIGKILL/可能 OOM, 0=正常退出）")
    }

    private var shutdownHook: Thread? = null

    /** 专用于 localhost 的客户端：**必须绕开应用代理**（否则用户配了系统/手动代理时本地请求会被代理走） */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(40, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    // ---------------------------------------------------------------------------------------------
    // 内核文件
    // ---------------------------------------------------------------------------------------------

    /** 引擎数据根目录 `<dataDir>/gopeed` */
    fun engineDir(): File = File(AppContext.dataDir, DIR_NAME)

    /** 应用设置（读取「下载线程数 / 代理」用于下发引擎运行配置；Preferences 句柄复用一份） */
    private val settings: SettingsRepository by lazy { SettingsRepository() }

    /** 内核可执行文件（主引擎：BT / 磁力 / HTTP 直链） */
    fun exeFile(): File = File(File(engineDir(), BIN_DIR_NAME), EXE_NAME)

    /** 内核可执行文件（ed2k 引擎：只承接 ed2k 任务） */
    fun ed2kExeFile(): File = File(File(engineDir(), BIN_DIR_NAME), ED2K_EXE_NAME)

    /** 实例对应的内核文件 */
    private fun exeOf(inst: Instance): File = if (inst == Instance.MAIN) exeFile() else ed2kExeFile()

    /** 引擎存储目录（bolt 数据库） */
    private fun storageDir(inst: Instance = Instance.MAIN): File = File(engineDir(), inst.storageName)

    /** 引擎日志文件（子进程 stdout/stderr 重定向到这里） */
    private fun logFile(inst: Instance = Instance.MAIN): File = File(engineDir(), inst.logName)

    private fun pidFile(inst: Instance = Instance.MAIN): File = File(engineDir(), inst.pidName)

    fun isInstalled(): Boolean = exeFile().isFile

    /** ed2k 内核是否就位（没有它就只有 BT/HTTP，ed2k 任务会被拦下） */
    fun isEd2kInstalled(): Boolean = ed2kExeFile().isFile

    /** 内核体积（引擎页展示用） */
    fun kernelSize(): Long = exeFile().takeIf { it.isFile }?.length() ?: 0L

    /** ed2k 内核体积 */
    fun ed2kKernelSize(): Long = ed2kExeFile().takeIf { it.isFile }?.length() ?: 0L

    /**
     * 同步「是否已导入内核」这一事实到 [state]（只做一次 stat）。
     * 运行中不动；未运行时按 exe 是否存在写回 INSTALLED / NOT_INSTALLED。
     * 应用启动与引擎页进入时各调一次即可（否则进程内状态可能滞后于磁盘）。
     */
    fun syncInstalledState() {
        if (_state.value == State.RUNNING) return
        _state.value = if (isInstalled()) State.INSTALLED else State.NOT_INSTALLED
    }

    /**
     * 从内核压缩包 / 可执行文件导入内核，支持：
     * - `.zip`（官方 `gopeed-web-<ver>-windows-amd64.zip`）：在包内按名找 `gopeed.exe`（任意层级）；
     * - `.exe`：直接作为内核拷入。
     * 导入前会先停掉正在运行的引擎（否则 exe 被占用、写入失败）。
     * @return 安装后的内核文件
     */
    fun installFromArchive(archive: File): File {
        require(archive.isFile) { "内核文件不存在：${archive.absolutePath}" }
        // 运行中的老内核必须先停：Windows 上正在执行的 exe 无法被覆盖
        if (_state.value == State.RUNNING) stop()
        val target = exeFile()
        target.parentFile?.mkdirs()

        val name = archive.name.lowercase()
        if (name.endsWith(".zip")) {
            var found = false
            ZipInputStream(archive.inputStream().buffered()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val entryName = entry.name.replace('\\', '/')
                    if (!entry.isDirectory && entryName.substringAfterLast('/').equals(EXE_NAME, ignoreCase = true)) {
                        target.outputStream().buffered().use { out -> zip.copyTo(out) }
                        found = true
                        break
                    }
                    entry = zip.nextEntry
                }
            }
            if (!found) {
                throw IllegalStateException("压缩包里没有找到 $EXE_NAME（请使用 Gopeed 官方 windows-amd64 包）")
            }
        } else {
            archive.copyTo(target, overwrite = true)
        }
        lastError = null
        _state.value = State.INSTALLED
        Log.i(TAG, "内核已导入：${target.absolutePath}（${kernelSize()} 字节）")
        return target
    }

    /** 删除内核（先停引擎）；存储目录保留，避免误删用户未完成任务的元数据 */
    fun uninstall() {
        if (_state.value == State.RUNNING) stop()
        runCatching { exeFile().delete() }
        _state.value = State.NOT_INSTALLED
        Log.i(TAG, "内核已删除")
    }

    // ---------------------------------------------------------------------------------------------
    // 进程生命周期
    // ---------------------------------------------------------------------------------------------

    /**
     * 启动引擎（幂等：已在运行直接返回端口）。
     *
     * 起两个子进程：主引擎（BT/磁力/HTTP，1.9.2）+ ed2k 引擎（1.9.3 去 UPnP）。
     * ed2k 内核缺失或启动失败**不影响主引擎**：只记一条告警，BT 侧照常可用。
     * @param downloadDir 引擎默认下载目录（实际落盘位置由每个任务的 `opts.path` 决定）
     * @return 主引擎 HTTP API 端口
     */
    fun start(downloadDir: File): Int {
        lastDownloadDir = downloadDir
        if (_state.value == State.RUNNING && (process?.isAlive == true)) return port
        val exe = exeFile()
        if (!exe.isFile) throw IllegalStateException("还没有导入 Gopeed 内核（缺少 ${exe.absolutePath}）")
        lastError = null
        runCatching { downloadDir.mkdirs() }
        return try {
            val p = startInstance(Instance.MAIN, downloadDir)
            _state.value = State.RUNNING
            // ed2k 引擎是「增强项」：失败不冒泡，避免一个内核把整个下载能力带崩。
            // 且必须**异步**启动：它的就绪上限是 60 秒，同步等会把整个应用启动卡住。
            if (isEd2kInstalled()) {
                val dir = downloadDir
                Thread({
                    runCatching { synchronized(ed2kLock) { startInstance(Instance.ED2K, dir) } }
                        .onFailure { Log.w(TAG, "ed2k 引擎启动失败（BT/HTTP 仍可用）：${it.message}") }
                }, "gopeed-ed2k-boot").apply { isDaemon = true }.start()
            } else {
                Log.w(TAG, "未找到 ed2k 内核 ${ed2kExeFile().absolutePath}，ed2k 任务不可用")
            }
            port
        } catch (e: Exception) {
            lastError = e.message
            Log.e(TAG, "引擎启动失败：${e.message}", e)
            throw e
        }
    }

    /** 启动单个实例；失败时清理句柄并抛出可展示的原因 */
    private fun startInstance(inst: Instance, downloadDir: File): Process {
        val exe = exeOf(inst)
        if (!exe.isFile) throw IllegalStateException("缺少内核 ${exe.absolutePath}")
        // 上一次应用被强杀可能留下孤儿进程：它仍占着 bolt 存储锁，必须先清掉
        killStaleProcess(inst)
        // pid 文件可能随数据目录一起被清掉，孤儿进程却还在：按可执行文件路径全量扫一遍
        killOrphansByExe(inst)
        runCatching { downloadDir.mkdirs() }
        val localPort = pickFreePort()
        val args = mutableListOf(
            exe.absolutePath,
            "-A", "127.0.0.1",
            "-P", localPort.toString(),
            "-d", storageDir(inst).absolutePath
        )
        val log = logFile(inst).also { it.parentFile?.mkdirs() }
        // 不截断，改为滚动一份 .prev：内核崩溃（panic / SIGSEGV / 被 OOM 杀）当场吐到 stderr 的
        // 那几行，是排「一起来就死」唯一的一手现场；若启动时清空，自愈重启刚好把证据擦掉。
        // 滚动后 /api/debug 的 gopeedEd2kLogPrev（或 gopeedLogPrev）就能看到上一次运行的结尾。
        runCatching {
            if (log.isFile && log.length() > 0L) {
                val prev = File(log.parentFile, log.name + ".prev")
                if (prev.exists()) prev.delete()
                log.renameTo(prev)
            }
        }
        // 留一行启动标记：日志被截断后仍能看出这一次是谁、什么时候、用什么参数起的进程
        runCatching {
            log.appendText(
                "[yunx] spawn ${exe.name} port=$localPort dir=${storageDir(inst).absolutePath} " +
                    "at=${java.time.LocalDateTime.now()}\n"
            )
        }
        val pb = ProcessBuilder(args)
            .directory(engineDir())
            // stdout/stderr 落地到文件：既不阻塞子进程，也留一份可排查的运行日志
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            .redirectError(ProcessBuilder.Redirect.appendTo(log))
        val p = pb.start()
        setProcess(inst, p)
        setPort(inst, localPort)
        registerShutdownHook()
        if (!awaitReady(inst)) {
            val exitCode = runCatching { p.exitValue() }.getOrNull()
            // 超时前先让 Go 进程自己吐一份 goroutine 栈（SIGQUIT 打到日志）：否则日志里只剩 banner，
            // 完全看不出它卡在存储锁、端口绑定还是网络握手上
            if (exitCode == null) dumpGoStacks(p, log)
            runCatching { p.destroyForcibly() }
            // 超时的进程可能还卡在 bolt 锁等待里：连它带其他同名孤儿一起清掉，别让下一次重试继续排队
            killOrphansByExe(inst)
            setProcess(inst, null)
            setPort(inst, 0)
            val limit = readyTimeoutOf(inst) / 1000
            val detail = if (exitCode != null) {
                "${inst.label}进程已退出（退出码 $exitCode），未能提供 HTTP 服务；详见 ${log.absolutePath}"
            } else {
                "${inst.label}启动超时（${limit}s 内未响应 /api/v1/info），详见 ${log.absolutePath}"
            }
            lastError = detail
            throw IllegalStateException(detail)
        }
        runCatching { pidFile(inst).writeText(p.pid().toString()) }
        Log.i(
            TAG,
            "${inst.label}已启动：pid=${p.pid()} port=${portOf(inst)} 内核=${exe.name} size=${exe.length()} " +
                "版本=${version(inst) ?: "未知"}"
        )
        return p
    }

    private fun setProcess(inst: Instance, p: Process?) {
        when (inst) {
            Instance.MAIN -> process = p
            Instance.ED2K -> ed2kProcess = p
        }
    }

    private fun processOf(inst: Instance): Process? = if (inst == Instance.MAIN) process else ed2kProcess

    private fun setPort(inst: Instance, value: Int) {
        when (inst) {
            Instance.MAIN -> port = value
            Instance.ED2K -> ed2kPort = value
        }
    }

    private fun portOf(inst: Instance): Int = if (inst == Instance.MAIN) port else ed2kPort

    /** 停止引擎（幂等）：先正常结束，超时强杀；非 Windows 平台行为一致 */
    fun stop() {
        stopInstance(Instance.ED2K)
        stopInstance(Instance.MAIN)
        if (_state.value == State.RUNNING) _state.value = State.INSTALLED
        Log.i(TAG, "引擎已停止")
        taskInsts.clear()
    }

    private fun stopInstance(inst: Instance) {
        val p = processOf(inst)
        setProcess(inst, null)
        pidFile(inst).takeIf { it.isFile }?.delete()
        setPort(inst, 0)
        if (p != null) {
            runCatching {
                p.destroy()
                if (!p.waitFor(STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    Log.w(TAG, "${inst.label}未在 ${STOP_TIMEOUT_MS}ms 内退出，强制结束")
                    p.destroyForcibly()
                    p.waitFor(2, TimeUnit.SECONDS)
                }
            }.onFailure { Log.w(TAG, "停止${inst.label}异常：${it.message}") }
            Log.i(TAG, "${inst.label}已停止")
        }
    }

    /** 重启（引擎页「重启引擎」）：先停再起 */
    fun restart(downloadDir: File): Int {
        stop()
        return start(downloadDir)
    }

    /**
     * 清掉上一次应用被强杀后残留的引擎进程（按 pid 文件精确匹配，不误伤用户自己装的 Gopeed）。
     * 匹配条件：pid 存活 且 该进程可执行文件路径就是本应用的内核 exe。
     */
    private fun killStaleProcess(inst: Instance) {
        val pid = pidFile(inst).takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull() ?: return
        pidFile(inst).delete()
        if (processOf(inst)?.pid() == pid) return
        val handle = ProcessHandle.of(pid).orElse(null) ?: return
        if (!handle.isAlive) return
        val cmd = runCatching { handle.info().command().orElse("") }.getOrDefault("")
        if (!cmd.equals(exeOf(inst).absolutePath, ignoreCase = true)) {
            Log.w(TAG, "pid $pid 存活但不是本应用的内核（$cmd），跳过清理")
            return
        }
        Log.w(TAG, "清理残留${inst.label}进程 pid=$pid")
        runCatching { handle.destroyForcibly() }
    }

    /**
     * 清理孤儿内核进程。
     *
     * 场景：应用被强杀后内核进程成为孤儿，pid 文件却随数据目录一起消失，
     * [killStaleProcess] 找不到它；而 gopeed 的 boltdb 存储是**独占文件锁**，
     * 新起的进程会卡在 bbolt.Open 的 flock 上（goroutine 1 sleep 循环），
     * 端口永远不监听（表现得就像「启动超时」），每次重试再留一个孤儿。
     *
     * 匹配三条任一即杀，避免漏掉换了 exe 路径的老版本孤儿：
     * 1) 可执行文件绝对路径 == 本实例内核；2) 可执行文件名相同；3) 命令行里带着本实例的存储目录。
     */
    private fun killOrphansByExe(inst: Instance) {
        val exe = runCatching { exeOf(inst) }.getOrNull() ?: return
        val target = exe.absolutePath
        val exeName = exe.name
        val storeDir = runCatching { storageDir(inst).absolutePath }.getOrDefault("")
        val self = processOf(inst)
        val hits = mutableListOf<Pair<ProcessHandle, String>>()
        runCatching {
            ProcessHandle.allProcesses().forEach { h ->
                if (h.pid() == self?.pid()) return@forEach
                val cmd = runCatching { h.info().command().orElse("") }.getOrDefault("")
                val cmdline = runCatching {
                    File("/proc/${h.pid()}/cmdline").takeIf { it.isFile }?.readText()?.replace('\u0000', ' ')
                        ?.trim().orEmpty()
                }.getOrDefault("")
                val why = when {
                    cmd.equals(target, ignoreCase = true) -> "同类内核"
                    cmd.substringAfterLast('/').equals(exeName, ignoreCase = true) -> "同名内核"
                    storeDir.isNotEmpty() && cmdline.contains(storeDir) -> "占用同一存储目录"
                    else -> null
                }
                if (why != null) hits += h to why
            }
        }
        if (hits.isEmpty()) return
        Log.w(TAG, "清理残留${inst.label}进程 " + hits.joinToString { "${it.first.pid()}(${it.second})" })
        hits.forEach { runCatching { it.first.destroyForcibly() } }
        // 等锁释放：内核退出时要落盘 bolt 文件，给 1.5 秒缓冲再启动新进程
        val deadline = System.currentTimeMillis() + 1_500L
        while (System.currentTimeMillis() < deadline && hits.any { it.first.isAlive }) Thread.sleep(100L)
    }

    /** 让 Go 子进程打印全部 goroutine 栈到它自己的 stderr（即日志文件），再读一眼 wchan/fd */
    private fun dumpGoStacks(p: Process, log: File) {
        runCatching {
            log.appendText("[yunx] 超时诊断：向 pid=${p.pid()} 发送 SIGQUIT（导出 goroutine 栈）\n")
        }
        runCatching { ProcessBuilder("kill", "-QUIT", p.pid().toString()).start().waitFor() }
        Thread.sleep(2_000L)
        runCatching {
            val wchan = File("/proc/${p.pid()}/wchan").takeIf { it.isFile }?.readText()?.trim().orEmpty()
            val fds = File("/proc/${p.pid()}/fd").list()?.size ?: -1
            val status = File("/proc/${p.pid()}/status").takeIf { it.isFile }?.readLines()
                ?.filter { it.startsWith("VmRSS") || it.startsWith("State") }?.joinToString("; ").orEmpty()
            log.appendText("[yunx] 超时诊断：wchan=$wchan fds=$fds $status\n")
        }
    }

    /** 每个实例的就绪超时：ed2k 内核启动明显更慢 */
    private fun readyTimeoutOf(inst: Instance): Long =
        if (inst == Instance.ED2K) ED2K_READY_TIMEOUT_MS else READY_TIMEOUT_MS

    /**
     * 进程诊断快照：本机与两个内核可执行文件匹配的所有进程 + 当前端口/句柄状态。
     * 排查「启动超时但日志只有 banner」时，先看这里有没有多余孤儿进程。
     */
    fun processSnapshot(): String {
        val rows = mutableListOf<String>()
        runCatching {
            ProcessHandle.allProcesses().forEach { h ->
                val cmd = runCatching { h.info().command().orElse("") }.getOrDefault("")
                if (!cmd.substringAfterLast('/').contains("gopeed")) return@forEach
                val cmdline = runCatching {
                    File("/proc/${h.pid()}/cmdline").takeIf { it.isFile }?.readText()
                        ?.replace('\u0000', ' ')?.trim().orEmpty()
                }.getOrDefault("")
                rows += "pid=${h.pid()} alive=${h.isAlive} cmd=$cmdline"
            }
        }
        Instance.values().forEach { inst ->
            rows += "${inst.label}: port=${portOf(inst)} handleAlive=${processOf(inst)?.isAlive ?: false}"
        }
        return rows.joinToString("\n")
    }

    private fun registerShutdownHook() {
        if (shutdownHook != null) return
        val hook = Thread {
            runCatching { stop() }
        }
        shutdownHook = hook
        runCatching { Runtime.getRuntime().addShutdownHook(hook) }
    }

    /** 取一个本机空闲端口（先探测再释放；与引擎实际绑定之间存在极小竞态，失败会重启重试） */
    private fun pickFreePort(): Int = ServerSocket(0).use { it.localPort }

    /** 轮询 `/api/v1/info` 直到引擎就绪 */
    private fun awaitReady(inst: Instance): Boolean {
        val deadline = System.currentTimeMillis() + readyTimeoutOf(inst)
        while (System.currentTimeMillis() < deadline) {
            processOf(inst)?.let { if (!it.isAlive) return false }
            if (runCatching { infoJson(portOf(inst)) }.isSuccess) return true
            Thread.sleep(200L)
        }
        return false
    }

    // ---------------------------------------------------------------------------------------------
    // HTTP API
    // ---------------------------------------------------------------------------------------------

    /** 引擎核心版本（`GET /api/v1/info` 的 `data.version`） */
    fun version(): String? = version(Instance.MAIN)

    private fun version(inst: Instance): String? = runCatching {
        infoJson(portOf(inst)).optString("version").takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun infoJson(p: Int): JSONObject = get("/api/v1/info", p)

    /**
     * 任务所属实例的端口。
     *
     * 先查内存映射（建任务时写入）；JVM 重启后映射为空，则依次探测两个实例有没有这个任务，
     * 命中哪个就记住哪个 —— 这样 ed2k 任务在应用重启后仍然能被正确路由，不会误报「任务不存在」。
     */
    private fun portForTask(engineTaskId: String): Int {
        taskInsts[engineTaskId]?.let { inst ->
            val p = portOf(inst)
            return if (p > 0) p else ensureInstance(inst)
        }
        for (inst in Instance.values()) {
            val p = portOf(inst)
            if (p <= 0) continue
            val hit = runCatching { get("/api/v1/tasks/$engineTaskId", p) }.isSuccess
            if (hit) {
                taskInsts[engineTaskId] = inst
                return p
            }
        }
        // 两个实例都没有 ⇒ 可能是 ed2k 内核按需启动、此刻还没被拉起（应用刚重启时最常见）。
        // 先把 ed2k 拉起来再查一次，否则会把「内核没启动」误报成「任务不存在」，进而判失败/重建。
        if (ed2kPort <= 0 && isEd2kInstalled() && lastDownloadDir != null) {
            val p = runCatching { ensureEd2kRunning() }.getOrDefault(0)
            if (p > 0 && runCatching { get("/api/v1/tasks/$engineTaskId", p) }.isSuccess) {
                taskInsts[engineTaskId] = Instance.ED2K
                return p
            }
        }
        // 仍然没有 ⇒ 交给主引擎，让调用方拿到「不存在」的原始错误
        return port
    }

    /** ed2k 内核是否在跑；没跑就先拉起来（幂等，失败抛可展示原因） */
    private fun ensureEd2kRunning(): Int {
        if (ed2kPort > 0 && ed2kProcess?.isAlive == true) return ed2kPort
        if (!isEd2kInstalled()) {
            throw IllegalStateException(
                "缺少 ed2k 内核（${ed2kExeFile().absolutePath}），无法下载 ed2k 链接"
            )
        }
        val dir = lastDownloadDir ?: throw IllegalStateException("引擎尚未启动，无法处理 ed2k 任务")
        synchronized(ed2kLock) {
            if (ed2kPort > 0 && ed2kProcess?.isAlive == true) return ed2kPort
            try {
                startInstance(Instance.ED2K, dir)
            } catch (e: Exception) {
                // 兜底：若 bolt 库仍被外部进程独占（flock 卡死且清不掉孤儿），
                // 把旧存储目录改名隔离，用全新库再起一次 —— 宁可丢 ed2k 的半截任务状态，也不能让 ed2k 永久不可用
                val moved = quarantineStorage(Instance.ED2K)
                if (!moved) throw e
                Log.w(TAG, "ed2k 存储目录已隔离，用新库重试：${e.message}")
                startInstance(Instance.ED2K, dir)
            }
        }
        return ed2kPort
    }

    /** 把实例存储目录改名隔离（返回是否成功移动），用于 bolt 文件锁卡死的兜底恢复 */
    private fun quarantineStorage(inst: Instance): Boolean = runCatching {
        val dir = storageDir(inst)
        if (!dir.exists()) return@runCatching false
        val bak = File(dir.parentFile, "${dir.name}.stale-${System.currentTimeMillis()}")
        val ok = dir.renameTo(bak)
        if (ok) Log.w(TAG, "${inst.label}存储已隔离为 ${bak.name}")
        ok
    }.getOrDefault(false)

    /**
     * 新建下载任务。
     * @param saveDir 落盘目录（**真实文件系统绝对路径**，引擎写不了虚拟路径）
     * @param fileName 落盘文件名（引擎自己拼 `saveDir/fileName`）；BT（磁力/种子）传空串，由引擎按元数据命名
     * @param headers 请求头（网盘直链需要 UA/Referer/Cookie）
     * @param connections 分片并发连接数（<=0 时不写，用引擎默认）；BT 不吃这个参数
     * @param label 业务标签（这里放本地任务 id，便于引擎侧排查）
     * @param trackers BT 任务的 tracker 列表（写进 `req.extra.trackers`，与全局 customTrackers 双保险）
     * @return 引擎任务 ID
     */
    fun createTask(
        url: String,
        saveDir: String,
        fileName: String,
        headers: Map<String, String> = emptyMap(),
        connections: Int = 0,
        label: String = "",
        trackers: List<String> = emptyList()
    ): String {
        val req = JSONObject().apply {
            put("url", url)
            // BT 的 req.extra 是 {trackers:[...]}，HTTP 的 req.extra 是 {header:{...}}：按需组装，互不影响
            if (headers.isNotEmpty() || trackers.isNotEmpty()) {
                put("extra", JSONObject().apply {
                    if (headers.isNotEmpty()) {
                        put("header", JSONObject().apply { headers.forEach { (k, v) -> put(k, v) } })
                    }
                    if (trackers.isNotEmpty()) {
                        put("trackers", JSONArray().apply { trackers.forEach { put(it) } })
                    }
                })
            }
            if (label.isNotBlank()) {
                put("labels", JSONObject().apply { put("yunxTaskId", label) })
            }
        }
        val opts = JSONObject().apply {
            put("path", saveDir)
            if (fileName.isNotBlank()) put("name", fileName)
            if (connections > 0) {
                put("extra", JSONObject().apply { put("connections", connections) })
            }
        }
        val body = JSONObject().apply {
            put("req", req)
            put("opts", opts)
        }
        // ed2k 走 1.9.3 专用实例：该内核的 BT 栈在本机会崩，但 ed2k 侧稳定，
        // 因此绝不能让 ed2k 任务进主引擎，也不能让 BT 任务进 ed2k 引擎。
        val isEd2k = url.trim().startsWith("ed2k://", ignoreCase = true)
        val targetPort = if (isEd2k) ensureEd2kRunning() else {
            if (port <= 0) throw IllegalStateException("引擎未运行")
            port
        }
        // 注意：新建任务的 `data` 是**任务 ID 字符串**，不是对象（与查询类接口不同）
        val id = requestEnvelope("POST", "/api/v1/tasks", body.toString(), targetPort).optString("data").trim()
        if (id.isBlank()) throw IllegalStateException("引擎未返回任务 ID")
        taskInsts[id] = if (isEd2k) Instance.ED2K else Instance.MAIN
        // 把实际下发的并发连接数打进日志，便于对照「界面显示的线程数」排查速度问题
        Log.i(
            TAG,
            "建任务：engineId=$id name=$fileName 实例=${if (isEd2k) "ed2k" else "main"} " +
                "connections=${if (connections > 0) connections else "引擎默认"}"
        )
        return id
    }

    /**
     * 查询任务状态（`GET /api/v1/tasks/{id}` → Task 对象）。
     *
     * ★ 绝不能再用上游移植过来的 `/api/v1/tasks/{id}/status`：gopeed 服务端**没有这个路由**
     *   （真实路由只有 `/{id}` 与 `/{id}/stats`，见上游 `pkg/rest/server.go`），调用必然 404，
     *   于是进度同步永远失败、界面一直看不到速度（看起来像引擎没启动）。
     *   改为读 Task 对象本身：
     *   - `status`：ready / running / wait / pause / error / done（见 `pkg/base/constants.go`）；
     *   - `progress.downloaded` / `progress.speed`（Task 内嵌的 Progress 结构）；
     *   - 总大小取 `meta.res.size`（Progress 里**没有** total）。
     */
    fun taskStatus(engineTaskId: String): TaskView {
        val data = get("/api/v1/tasks/$engineTaskId", portForTask(engineTaskId))
        val progress = data.optJSONObject("progress")
        val res = data.optJSONObject("meta")?.optJSONObject("res")
        return TaskView(
            id = data.optString("id").ifBlank { engineTaskId },
            status = data.optString("status"),
            downloaded = progress?.optLong("downloaded") ?: 0L,
            total = res?.optLong("size") ?: 0L,
            speed = progress?.optLong("speed") ?: 0L
        )
    }

    /**
     * 引擎任务的失败详情（`GET /api/v1/tasks/{id}`）。
     *
     * Gopeed 的 Task 对象里带 `error` 字段（失败时的原始原因），但它**只存在 REST 响应里**——
     * 子进程日志只有启动 banner，不记任务级错误。取不到 `error` 时兜底返回整份 JSON，
     * 保证日志里一定能看到引擎给出的原因（否则只剩「引擎下载失败」这种没信息量的统一文案）。
     */
    fun taskError(engineTaskId: String): String? = runCatching {
        val data = get("/api/v1/tasks/$engineTaskId", portForTask(engineTaskId))
        data.optString("error").trim().ifEmpty { data.optString("err").trim() }
            .ifEmpty { data.toString() }
    }.getOrNull()

    /**
     * 该任务**实际**的并发连接数（`GET /api/v1/tasks/{id}/stats` 的 `connections` 数组长度）。
     * 配置里传了 32 不等于引擎真的开了 32 条连接：界面用真实值显示，取不到返回 null（回退到配置值）。
     */
    fun taskConnections(engineTaskId: String): Int? = runCatching {
        get("/api/v1/tasks/$engineTaskId/stats", portForTask(engineTaskId))
            .optJSONArray("connections")?.length()
    }.getOrNull()

    /**
     * P2P 任务的 peer 概览（BT 磁力/种子 / ed2k）。
     *
     * `GET /api/v1/tasks/{id}/stats` 的 `data` 是 `{snapshot, runtime}`：
     * - BT：runtime = `{totalPeers, activePeers, connectedSeeders, connectedLeechers, peers[]}`；
     * - ed2k：runtime = `{activePeers, totalPeers, peers[]}`（没有 seeds 概念，`seeds` 记 -1）；
     * - HTTP：没有 runtime（连接信息是 `snapshot.connections`），这里返回 null。
     *
     * 取不到的字段一律记 -1，UI 据此决定要不要显示（不显示比显示个假的 0 诚实）。
     */
    data class PeerInfo(
        /** 已连接的做种者数（BT 有，ed2k 无 → -1） */
        val seeds: Int,
        /** 当前活跃 peer 连接数 */
        val peers: Int,
        /** 已知 peer 总数（含未连接的） */
        val total: Int
    )

    fun taskPeerInfo(engineTaskId: String): PeerInfo? = runCatching {
        val data = get("/api/v1/tasks/$engineTaskId/stats", portForTask(engineTaskId))
        // 兼容：老版本内核可能把字段平铺在 data 上而非包在 runtime 里
        val rt = data.optJSONObject("runtime") ?: data
        val seeds = rt.optInt("connectedSeeders", -1)
        val peers = rt.optInt("activePeers", -1)
        val total = rt.optInt("totalPeers", -1)
        if (seeds < 0 && peers < 0 && total < 0) null else PeerInfo(seeds, peers, total)
    }.getOrNull()

    /**
     * 引擎里是否还有未结束的任务（ready / running / wait）。
     * 用于「切回内置下载器时要不要停引擎」这类判断：有任务在跑就别停，否则会把它们打断。
     * 两个实例都要看：ed2k 任务只存在于 ed2k 引擎里。
     */
    fun hasActiveTasks(): Boolean = Instance.values().any { inst ->
        val p = portOf(inst)
        p > 0 && runCatching {
            val tasks = getList("/api/v1/tasks", p)
            (0 until tasks.length()).any { i ->
                val status = tasks.optJSONObject(i)?.optString("status").orEmpty()
                status == TaskStatus.READY || status == TaskStatus.RUNNING || status == TaskStatus.WAIT
            }
        }.getOrDefault(false)
    }

    /**
     * 启动后自动续传：把两个引擎里「状态=pause 且没下完」的任务重新 `continue` 一次。
     *
     * ★ 为什么需要：引擎把任务元数据存在自己的 bolt 库里，应用重启后任务还在，但状态会落成
     *   `pause`（不是自动开跑）。用户必须进页面手动点「继续」，否则重启期间下载一直停着。
     *   冷启动时引擎自己也不会主动恢复（它只按库里状态被动等待指令）。
     *
     * ★ 只续「有进度但没下完」的：`total>0 && done>=total` 的已完成残留不动；
     *   `error` 状态不碰（那是真失败，续了也是立刻再失败，交给用户在界面上重试）。
     *
     * ★ 设 `YUNX_AUTO_RESUME=0` 可整体关掉（故意暂停、重启后想保持暂停的场景）。
     *
     * @return 实际续传的任务数
     */
    fun resumeInterruptedTasks(): Int {
        if (System.getenv("YUNX_AUTO_RESUME")?.trim() == "0") {
            Log.i(TAG, "自动续传已关闭（YUNX_AUTO_RESUME=0）")
            return 0
        }
        var resumed = 0
        Instance.values().forEach { inst ->
            val p = portOf(inst)
            if (p <= 0) return@forEach
            val tasks = runCatching { getList("/api/v1/tasks", p) }.getOrNull() ?: return@forEach
            for (i in 0 until tasks.length()) {
                val t = tasks.optJSONObject(i) ?: continue
                if (t.optString("status") != TaskStatus.PAUSE) continue
                val id = t.optString("id")
                if (id.isBlank()) continue
                val progress = t.optJSONObject("progress")
                val done = progress?.optLong("downloaded") ?: 0L
                val total = t.optJSONObject("meta")?.optJSONObject("res")?.optLong("size") ?: 0L
                if (total > 0 && done >= total) continue
                runCatching { continueTask(id) }
                    .onSuccess {
                        resumed++
                        Log.i(TAG, "${inst.label}自动续传：id=$id name=${t.optString("name")} 已下=${done}B/${total}B")
                    }
                    .onFailure { Log.w(TAG, "${inst.label}自动续传失败：id=$id ${it.message}") }
            }
        }
        if (resumed > 0) Log.i(TAG, "自动续传完成：共 $resumed 个任务")
        return resumed
    }

    /**
     * 调试用：按实例名（`main` / `ed2k`）取引擎的**原始** JSON 文本，不做信封校验。
     *
     * 存在的意义：`get()` 会把「code != 0 / HTTP 非 2xx」统一抛异常、把 `data:null` 变成空对象，
     * 于是「任务真的不存在」和「任务存在但状态是 pause」在应用侧看起来一模一样。
     * 排查 ed2k 续传这类两实例路由问题时，必须看到引擎原话（HTTP 码 + body）。
     */
    fun debugRaw(instKey: String, path: String): String {
        val inst = Instance.values().firstOrNull { it.key.equals(instKey, ignoreCase = true) }
            ?: return "<unknown instance '$instKey'>"
        val p = portOf(inst)
        if (p <= 0) return "<${inst.label} not running>"
        return runCatching {
            client.newCall(Request.Builder().url("http://127.0.0.1:$p$path").get().build()).execute().use { resp ->
                "HTTP ${resp.code} ${resp.body?.string().orEmpty()}"
            }
        }.getOrElse { "<error: ${it.javaClass.simpleName}: ${it.message}>" }
    }

    fun pauseTask(engineTaskId: String) {
        requestEnvelope("PUT", "/api/v1/tasks/$engineTaskId/pause", null, portForTask(engineTaskId))
    }

    fun continueTask(engineTaskId: String) {
        requestEnvelope("PUT", "/api/v1/tasks/$engineTaskId/continue", null, portForTask(engineTaskId))
    }

    fun deleteTask(engineTaskId: String) {
        requestEnvelope("DELETE", "/api/v1/tasks/$engineTaskId", null, portForTask(engineTaskId))
        taskInsts.remove(engineTaskId)
    }

    /**
     * 引擎任务详情（`GET /api/v1/tasks/{id}` → `meta.res`）。
     *
     * `/status` 只给进度，**不给名字**；而磁力（BT）任务的真实名字是引擎解析出元数据之后才有的，
     * 落盘位置也随之下发。所以完成磁力任务时必须补读一次详情来修正保存路径与显示名。
     */
    data class TaskDetail(
        /** 资源名：磁力就是种子名（单文件种子=文件名，多文件种子=种子的顶级目录名） */
        val name: String,
        /** 文件个数（多文件种子 > 1） */
        val fileCount: Int,
        /** 落盘是**目录**（`<下载目录>/<种子名>/...`）还是单个文件（`<下载目录>/<种子名>`） */
        val folder: Boolean
    )

    fun taskDetail(id: String): TaskDetail {
        val data = get("/api/v1/tasks/$id", portForTask(id))
        val res = data.optJSONObject("meta")?.optJSONObject("res")
        val files = res?.optJSONArray("files")
        val count = files?.length() ?: 0
        // 文件带 path ⇒ 种子有自己的根目录（BT 侧 FilePathMaker 返回「种子名/子路径」）；
        // 只有单个文件且 path 为空时，落盘才是「下载目录/文件名」这一个文件
        val hasSubPath = (0 until count).any {
            files?.optJSONObject(it)?.optString("path").orEmpty().isNotBlank()
        }
        return TaskDetail(
            name = res?.optString("name").orEmpty().ifBlank { data.optString("name") },
            fileCount = count,
            folder = hasSubPath || count > 1
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 全局配置（最大同时运行任务数等）
    // ---------------------------------------------------------------------------------------------

    /**
     * 读取引擎当前全局配置（`GET /api/v1/config` 的 `data` 对象）。
     * 包含 `downloadDir` / `maxRunning` / `proxy` / `protocolConfig` 等全部字段。
     */
    fun getConfig(): JSONObject = get("/api/v1/config")

    /**
     * 全量写入引擎全局配置（`PUT /api/v1/config`）。
     * 注意：Gopeed 的 `PutConfig` 是**整体替换**，调用方必须传完整配置对象
     * （通常先 [getConfig] 再改个别字段后回写，避免冲掉 downloadDir / proxy 等）。
     */
    fun putConfig(config: JSONObject) {
        requestEnvelope("PUT", "/api/v1/config", config.toString(), port)
    }

    /**
     * ed2k 实例的运行配置：只下发「并发上限 + 禁 DHT + 固定 BT 端口为 0」。
     *
     * ★ 为什么单独下发：ed2k 引擎跑的是 1.9.3，它的 BT 栈本机会崩。它永远不该接 BT 任务，
     *   所以顺手把 DHT 关掉、BT 监听端口置 0，避免它在后台偷偷起 DHT 节点吃内存/触发那条崩溃路径。
     */
    private fun applyEd2kConfig(maxRunning: Int) {
        val p = ed2kPort
        if (p <= 0) return
        runCatching {
            val cfg = get("/api/v1/config", p)
            cfg.put("maxRunning", maxRunning.coerceAtLeast(1))
            val protocols = cfg.optJSONObject("protocolConfig") ?: JSONObject()
            val bt = protocols.optJSONObject("bt") ?: JSONObject()
            bt.put("disableDht", true)
            bt.put("listenPort", 0)
            bt.put("seedKeep", false)
            bt.put("seedRatio", 0)
            bt.put("seedTime", 1)
            protocols.put("bt", bt)
            // ed2k 自己的监听端口：默认 0（纯出站，等价 Low ID）。要用固定端口（配合路由放行）
            // 用 YUNX_ED2K_LISTEN_PORT 打开；udpPort 跟 listenPort+1，同样只在显式配置时下发。
            // ★ 引擎侧的 ed2k 协议配置键就是 "ed2k"（见 gopeed internal/protocol/ed2k/config.go），
            //   不在这里塞别的键，未知键会被引擎忽略。
            val ed2kProto = protocols.optJSONObject("ed2k")
            val ed2kListen = System.getenv("YUNX_ED2K_LISTEN_PORT")?.toIntOrNull()?.coerceIn(0, 65535) ?: 0
            if (ed2kProto != null && ed2kListen > 0) {
                ed2kProto.put("listenPort", ed2kListen)
                if (ed2kProto.optInt("udpPort", 0) == 0) ed2kProto.put("udpPort", ed2kListen + 1)
                protocols.put("ed2k", ed2kProto)
            }
            cfg.put("protocolConfig", protocols)
            requestEnvelope("PUT", "/api/v1/config", cfg.toString(), p)
            Log.i(TAG, "ed2k 引擎配置已下发：maxRunning=${maxRunning.coerceAtLeast(1)} DHT=off ed2k监听端口=${if (ed2kProto != null && ed2kListen > 0) ed2kListen else 0}")
        }.onFailure { Log.w(TAG, "ed2k 引擎配置下发失败：${it.message}") }
    }

    /**
     * 下发「引擎运行期由应用决定的配置」：并发上限 `maxRunning` + BT 不做种。
     *
     * ★ 为什么必须在启动后走 REST 写回：启动参数里的 `downloadConfig` **只在空库首次生效**——
     *   Gopeed 的 `Downloader.Setup()` 一旦读到 bolt 里存过的配置，就整个替换掉启动配置。
     *   导入内核后每次冷启动读到的都是库里那份旧值，启动参数里写什么都不算数。
     *
     * ★ 只改这两处、其余字段原样带回：GET 到的整份配置直接 PUT 回去，
     *   `downloadDir` / `proxy` / `trackers` 等仍是库里已有的值，不会被冲掉。
     *
     * 并发上限——引擎自己就有多任务调度：超出上限的新任务置为 `wait` 塞进队列，
     * 有任务结束时引擎自己补位。这里只负责把设置值下发下去（默认曾是 1，等于引擎永远单任务）。
     *
     * BT 不做种——Gopeed 的 bt 默认 `seedKeep=false, seedRatio=1.0, seedTime=7200`：
     * 下载完还会继续上传，直到分享率 1.0 或满 2 小时。桌面同样不希望下完还占带宽。
     * ★ 坑：`seedRatio=0 && seedTime=0 && seedKeep=false` **不是「关」**——三个停止条件都不成立
     *   ⇒ 循环永不退出，等于永远做种。真正能立刻停的是 `seedTime=1`（秒）。
     *
     * @param maxRunning 最大同时运行任务数，<1 时按 1 处理
     * @param wakeQueued 是否顺手唤醒在队列里等待的任务（调大上限时需要；引擎自己不会放行队列）
     * @return 实际下发的上限；引擎未运行时返回 null（下次启动会带上新值）
     */
    fun applyRuntimeConfig(maxRunning: Int, wakeQueued: Boolean = true): Int? {
        if (_state.value != State.RUNNING) return null
        val value = maxRunning.coerceAtLeast(1)
        val cfg = getConfig()
        cfg.put("maxRunning", value)
        val protocols = cfg.optJSONObject("protocolConfig") ?: JSONObject()
        // BT：不做种 + tracker 列表 + DHT 开关
        val bt = protocols.optJSONObject("bt") ?: JSONObject()
        bt.put("seedKeep", false)
        bt.put("seedRatio", 0)
        bt.put("seedTime", 1)
        // tracker 列表：内置优质默认列表（用户可在「下载引擎」页自定义）。
        // 公网磁力/种子在 DHT 受限（运营商封 UDP、无公网 IP）时全靠它找到 peer —— 缺了它就会一直「解析中」。
        val trackers = settings.resolvedBtTrackers()
        bt.put("customTrackers", JSONArray().apply { trackers.forEach { put(it) } })
        // DHT：默认开（disableDht=false）。关掉后只靠 tracker/PEX 找 peer。
        bt.put("disableDht", !settings.btDhtEnabled)
        // BT 监听端口：默认 0 = 每次随机，入站连接难以穿透，NAT 下速度明显差。
        // 固定端口才可能被路由器/防火墙放行；允许用 YUNX_BT_PORT 覆盖（0 表示保持随机）。
        if (bt.optInt("listenPort", 0) == 0) {
            val port = System.getenv("YUNX_BT_PORT")?.toIntOrNull()?.coerceIn(0, 65535) ?: 51413
            if (port > 0) bt.put("listenPort", port)
        }
        protocols.put("bt", bt)
        // HTTP 全局连接数：对齐设置里的「下载线程数（通用）」。引擎自带的默认只有 16，
        // 且任务级 opts.extra.connections 才是最终生效值——这里只是兜底，保证任何任务都不会退化成低连接。
        val httpConnections = defaultHttpConnections()
        val http = protocols.optJSONObject("http") ?: JSONObject()
        http.put("connections", httpConnections)
        // 任务没自带 UA 时（如手动粘贴直链）gopeed 会用这里的值；留空会让 CDN 收到空 UA 而被限速
        if (http.optString("userAgent").isBlank()) {
            http.put("userAgent", DEFAULT_HTTP_UA)
        }
        protocols.put("http", http)
        cfg.put("protocolConfig", protocols)
        // 代理：与内置下载器保持一致（引擎默认不启用代理 ⇒ 用户配了代理时会被绕过，海外线路可能极慢）
        val proxy = proxyJson()
        cfg.put("proxy", proxy)
        putConfig(cfg)
        if (wakeQueued) wakeQueuedTasks(value)
        applyEd2kConfig(value)
        Log.i(
            TAG,
            "已下发引擎运行配置：maxRunning=$value http连接数=$httpConnections 代理=$proxy BT不做种=$bt"
        )
        return value
    }

    /** 全局 HTTP 连接数默认值：与「设置 → 下载线程数（通用）」一致（引擎自带默认仅 16） */
    private fun defaultHttpConnections(): Int =
        runCatching { settings.downloadThreadsFor(DownloadPlatform.GENERIC) }.getOrDefault(32)
            .coerceIn(1, 512)

    /**
     * 把应用里的代理设置映射成 gopeed 的 `DownloaderProxyConfig`：
     * - 直连：`enable=false`
     * - 系统代理：`enable=true, system=true`（gopeed 自己读系统代理，且原生支持 PAC）
     * - 手动：`enable=true, scheme=http, host=host:port`
     *
     * 为什么要同步：应用自身的 HTTP 客户端（含内置下载器）都跟随该设置，而引擎默认直连，
     * 用户配了代理时引擎会被绕过 —— 海外线路可能慢到不可用。两套下载器必须口径一致。
     */
    private fun proxyJson(): JSONObject {
        val json = JSONObject()
        when (settings.proxyMode) {
            SettingsRepository.PROXY_MODE_SYSTEM -> {
                json.put("enable", true)
                json.put("system", true)
            }
            SettingsRepository.PROXY_MODE_MANUAL -> {
                val host = settings.proxyHost.trim()
                val port = settings.proxyPort
                if (host.isNotBlank() && port in 1..65535) {
                    json.put("enable", true)
                    json.put("system", false)
                    json.put("scheme", "http")
                    // gopeed 的 Host 直接进 url.URL.Host ⇒ 必须带端口
                    json.put("host", "$host:$port")
                } else {
                    json.put("enable", false)
                }
            }
            else -> json.put("enable", false)
        }
        return json
    }

    /**
     * 影响「引擎运行配置」的设置签名（并发上限之外的部分：连接数、代理、BT tracker/DHT）。
     * 调用方把它与并发上限拼成缓存键：任一项在设置里改了都要重新下发，而不是只在并发数变化时。
     */
    fun settingsSignature(): String = runCatching {
        "${defaultHttpConnections()}|${settings.proxyMode}|${settings.proxyHost}|${settings.proxyPort}" +
            "|${settings.btDhtEnabled}|${settings.btTrackers}"
    }.getOrDefault("")

    /**
     * 按空位数唤醒引擎里 status=wait 的排队任务。
     *
     * ★ 为什么还要自己补位：引擎只在**有任务结束**时补一个空位（`notifyRunning` 每次只放行一个），
     *   把上限从 3 调到 5 时已排队的任务不会自己动，得由我们按空位数逐个唤醒。
     *   唤醒用 `PUT /api/v1/tasks/{id}/continue`：对 `wait` 任务等价于「上车」。
     *   注意 `Continue` 的 `needPauseCount = min(上限, 要继续的数量) - 空位数`，**只有没有空位时才 > 0**
     *   （那时它会去暂停一个正在跑的任务给新任务让路）——所以这里严格按「空位数」放行，
     *   绝不越过上限，也就绝不会把正在下载的任务挤下去。
     *
     * ★ 调小时不打断已经在跑的任务：它们继续跑完，只是不再补位（引擎的 PutConfig 不做重新平衡）。
     */
    private fun wakeQueuedTasks(maxRunning: Int) {
        Instance.values().forEach { inst ->
            val p = portOf(inst)
            if (p <= 0) return@forEach
            val tasks = runCatching { getList("/api/v1/tasks", p) }.getOrNull() ?: return@forEach
            var running = 0
            val waiting = ArrayList<String>()
            for (i in 0 until tasks.length()) {
                val t = tasks.optJSONObject(i) ?: continue
                when (t.optString("status")) {
                    TaskStatus.RUNNING -> running++
                    TaskStatus.WAIT -> t.optString("id").takeIf { it.isNotBlank() }?.let { waiting.add(it) }
                }
            }
            var free = maxRunning - running
            var woken = 0
            for (id in waiting) {
                if (free <= 0) break
                runCatching { continueTask(id) }
                    .onFailure { Log.w(TAG, "唤醒排队任务失败：engineId=$id ${it.message}") }
                free--
                woken++
            }
            Log.i(
                TAG,
                "并发上限已更新（${inst.label}）：maxRunning=$maxRunning 在跑=$running 排队=${waiting.size} 唤醒=$woken"
            )
        }
    }

    /** `GET` 列表类接口：`data` 是 JSON 数组（与返回对象的 [get] 区分） */
    private fun getList(path: String, p: Int = port): JSONArray =
        requestEnvelope("GET", path, null, p).optJSONArray("data") ?: JSONArray()

    /** `GET`：返回信封里的 `data` 对象（查询类接口的 `data` 都是对象） */
    private fun get(path: String, p: Int = port): JSONObject =
        requestEnvelope("GET", path, null, p).optJSONObject("data") ?: JSONObject()

    /** 端口反查实例（自愈时需要知道该拉哪个内核） */
    private fun instOfPort(p: Int): Instance? =
        Instance.values().firstOrNull { portOf(it) == p && p > 0 }

    /**
     * 确保实例可用：在跑就直接给端口；进程死了就**就地重启**并返回新端口。
     *
     * ★ 这一条是「引擎崩了但界面还显示运行中」的解药：内核被 OOM 或自身 bug 打死后，
     *   原来的 `state` 仍旧是 RUNNING，之后所有任务都报 `Failed to connect to 127.0.0.1:xxxx`，
     *   只能重启整个应用。现在在第一次调用失败时就会自动把内核拉回来。
     */
    @Synchronized
    private fun ensureInstance(inst: Instance): Int {
        val p = portOf(inst)
        if (p > 0 && processOf(inst)?.isAlive == true) return p
        val dir = lastDownloadDir ?: return p
        if (!exeOf(inst).isFile) return p
        Log.w(TAG, "${inst.label}未存活，尝试自动重启")
        noteExit(inst)
        setProcess(inst, null)
        setPort(inst, 0)
        startInstance(inst, dir)
        if (inst == Instance.MAIN) _state.value = State.RUNNING
        return portOf(inst)
    }

    /**
     * 发一次请求并解析统一信封 `{code,msg,data}`，返回整个信封。
     * `code != 0` 或 HTTP 非 2xx 一律抛 [IllegalStateException]（消息取服务端 `msg`，便于直接展示）。
     * 调用方按需从信封里取 `data`（对象或字符串）。
     *
     * 连接层失败（内核已死）会触发一次自愈重启 + 重试；**POST 不重试**（建任务重放会产生重复任务）。
     */
    private fun requestEnvelope(method: String, path: String, body: String?, targetPort: Int = port): JSONObject {
        if (targetPort <= 0) throw IllegalStateException("引擎未运行")
        return try {
            doRequest(method, path, body, targetPort)
        } catch (e: java.io.IOException) {
            val inst = instOfPort(targetPort) ?: throw e
            Log.w(TAG, "${inst.label}请求失败（${e.message}），尝试自愈后重试")
            val newPort = runCatching { ensureInstance(inst) }.getOrDefault(0)
            if (newPort <= 0 || newPort == targetPort || method == "POST") throw e
            doRequest(method, path, body, newPort)
        }
    }

    private fun doRequest(method: String, path: String, body: String?, currentPort: Int): JSONObject {
        val url = "http://127.0.0.1:$currentPort$path"
        val builder = Request.Builder().url(url)
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            else -> {
                val payload = (body ?: "{}").toRequestBody("application/json; charset=utf-8".toMediaType())
                if (method == "POST") builder.post(payload) else builder.put(payload)
            }
        }
        client.newCall(builder.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (text.isBlank()) {
                if (!resp.isSuccessful) throw IllegalStateException("引擎返回 HTTP ${resp.code}")
                return JSONObject()
            }
            val json = runCatching { JSONObject(text) }.getOrElse {
                throw IllegalStateException("引擎响应不是合法 JSON（HTTP ${resp.code}）：${text.take(200)}")
            }
            val code = json.optInt("code")
            if (code != 0) {
                val msg = json.optString("msg").takeIf { it.isNotBlank() } ?: "引擎调用失败（code=$code）"
                throw IllegalStateException(msg)
            }
            return json
        }
    }
}
