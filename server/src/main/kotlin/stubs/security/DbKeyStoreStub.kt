package com.yunx.app.data.security

import java.io.File
import java.security.SecureRandom

/**
 * 服务端（Linux）版的凭证主密钥存储。
 *
 * 桌面版把密钥按「宽松 / 普通 / 严格」三档包裹，其中后两档依赖 Windows 的注册表机器指纹
 * 与 DPAPI；飞牛上没有这些东西，所以这里只实现「宽松」一档：32 字节随机密钥明文存放在
 * `<数据目录>/credential.key`，权限由 FPK 安装时设定的运行用户保证（0600）。
 *
 * 对外 API 与桌面版保持一致（same class name / same package），数据层源码无需改动即可复用。
 */
enum class DbEncryptionLevel(val id: String, val label: String) {
    LOOSE("loose", "宽松"),
    NORMAL("normal", "普通"),
    STRICT("strict", "较为严格"),
    STRICTEST("strictest", "严格");

    /** 服务端只支持宽松档：另外两档需要 Windows 的机器指纹 / DPAPI */
    val isSupported: Boolean get() = this == LOOSE

    val isMachineBound: Boolean get() = false

    companion object {
        fun fromId(id: String?): DbEncryptionLevel =
            entries.firstOrNull { it.id == id } ?: LOOSE
    }
}

object DbKeyStore {

    const val KEY_FILE = "credential.key"

    /** 机器指纹不可用（桌面版在无注册表/无 DPAPI 时抛出；服务端保留类型以便调用方兼容） */
    class MachineFingerprintUnavailable(message: String = "当前系统不支持机器指纹加密") : Exception(message)

    fun keyFile(dbDir: File, legacyDataDir: File = dbDir): File {
        val primary = File(dbDir, KEY_FILE)
        if (primary.exists()) return primary
        val legacy = File(legacyDataDir, KEY_FILE)
        return if (legacy.exists() && legacy.canonicalPath != primary.canonicalPath) legacy else primary
    }

    fun isWrapped(file: File): Boolean = false

    /** 读取主密钥；不存在则生成一把 32 字节随机密钥落盘（0600） */
    fun loadOrCreate(file: File, level: DbEncryptionLevel): ByteArray {
        if (file.exists()) {
            val raw = file.readBytes()
            require(raw.size == 32) { "invalid credential key file" }
            return raw
        }
        val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }
        file.parentFile?.mkdirs()
        file.writeBytes(fresh)
        runCatching { file.setReadable(false, false); file.setReadable(true, true) }
        runCatching { file.setWritable(false, false); file.setWritable(true, true) }
        return fresh
    }

    fun switchLevel(file: File, from: DbEncryptionLevel, to: DbEncryptionLevel) {
        require(to.isSupported) { "服务端只支持「宽松」档：${to.label}" }
        loadOrCreate(file, from)
    }

    fun unwrap(wrapped: String, level: DbEncryptionLevel): ByteArray {
        throw MachineFingerprintUnavailable("该密钥文件由 Windows 端包裹，服务端无法解包；请在网页端重新添加账号")
    }
}
