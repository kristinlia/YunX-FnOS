package com.yunx.app.server

import com.yunx.app.util.Log
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * 管理密码存储。
 *
 * 密码以 PBKDF2-SHA256 哈希保存在 `<数据目录>/credentials.json`：
 * 环境变量 `YUNX_PASSWORD`（安装向导里填的那个）只在**首次**生成哈希时作为种子用一次，
 * 之后一律以文件为准。这样「应用设置 → 修改密码」改完重启不会被启动脚本写回旧值，
 * 也不会因为 start.sh 每次重写 app.env 而失效。
 */
class Credentials(private val file: File) {

    private val rnd = SecureRandom()
    private val lock = Any()

    private data class Record(
        val username: String,
        val salt: ByteArray,
        val hash: ByteArray,
        val iterations: Int
    )

    /** 当前登录名（文件里存的优先） */
    fun username(fallback: String): String = load()?.username ?: fallback

    fun verify(user: String, pwd: String): Boolean {
        val rec = load() ?: return false
        if (rec.username != user) return false
        return MessageDigest.isEqual(hash(pwd, rec.salt, rec.iterations), rec.hash)
    }

    /** 改密码；成功返回 null，失败返回可直接展示的中文原因 */
    fun change(oldPassword: String, newPassword: String): String? = synchronized(lock) {
        val rec = load() ?: return "密码尚未初始化，请重启应用"
        if (newPassword.length < MIN_LENGTH) return "新密码至少 $MIN_LENGTH 位"
        if (newPassword == oldPassword) return "新密码不能与原密码相同"
        if (!MessageDigest.isEqual(hash(oldPassword, rec.salt, rec.iterations), rec.hash)) return "原密码不正确"
        write(rec.username, newPassword)
        null
    }

    /** 首次启动/从旧版本升级后把已有密码落成哈希；已经是哈希存储则不动 */
    fun seedIfMissing(seedPassword: String, seedUser: String): Boolean = synchronized(lock) {
        if (file.isFile) return false
        write(seedUser, seedPassword)
        true
    }

    private fun write(user: String, pwd: String) {
        val salt = ByteArray(16).also { rnd.nextBytes(it) }
        val iterations = ITERATIONS
        val h = hash(pwd, salt, iterations)
        val obj = JSONObject()
            .put("username", user)
            .put("algo", "PBKDF2WithHmacSHA256")
            .put("iterations", iterations)
            .put("salt", Base64.getEncoder().encodeToString(salt))
            .put("hash", Base64.getEncoder().encodeToString(h))
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(obj.toString(2))
            // 只有属主可读：哈希本身不能当密码用，但也没必要给别的账号看
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
        }
        Log.i("YunX-Auth", "密码哈希已写入 ${file.absolutePath}")
    }

    private fun load(): Record? = runCatching {
        if (!file.isFile) return@runCatching null
        val o = JSONObject(file.readText())
        val salt = Base64.getDecoder().decode(o.getString("salt"))
        val hash = Base64.getDecoder().decode(o.getString("hash"))
        Record(o.optString("username", "admin"), salt, hash, o.optInt("iterations", ITERATIONS))
    }.getOrNull()

    private fun hash(pwd: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pwd.toCharArray(), salt, iterations, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    companion object {
        /** PBKDF2 迭代次数：单次校验 ~100ms 量级，防离线爆破 */
        const val ITERATIONS = 200_000

        /** 新密码最短长度 */
        const val MIN_LENGTH = 6
    }
}
