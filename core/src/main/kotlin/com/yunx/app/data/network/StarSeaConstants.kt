package com.yunx.app.data.network

/**
 * 星海「中文口令解析」服务常量（夸克 / UC）。
 *
 * 用途：把中文口令（如「绝对有效 咐置松君杂货铺叩苓」这种不是分享链接的文本）解析成 `pwd_id`，
 * 之后由应用自己的链路继续（`pan.quark.cn/s/<pwd_id>` → getShareToken → 列表 → 取链），
 * 所以这里**只做口令 → pwd_id 这一步**，不下发 stoken、也不碰用户 Cookie（见 [StarSeaApi]）。
 *
 * ★ API Key 不从源码读取，改为运行期注入，避免仓库里出现可用密钥：
 *   1) 环境变量 `STARSEA_API_KEY`（FPK 场景写进 `/etc/app.env` 或启动脚本）；
 *   2) JVM 参数 `-Dstarsea.api.key=...`；
 *   3) 都没有时为空串，中文口令解析会拿不到数据（其余网盘链路不受影响）。
 */
object StarSeaConstants {

    /** 服务根地址（HTTPS 反代，海外节点） */
    const val BASE_URL = "https://starsea-api.qwq.pics"

    /** 中文口令解析接口 */
    const val RESOLVE_URL = "$BASE_URL/api/resolve"

    /** 鉴权头 `X-API-Key` 的值：优先环境变量，其次 JVM 参数，缺省为空（功能降级，不影响其他网盘） */
    val API_KEY: String = System.getenv("STARSEA_API_KEY")
        ?.takeIf { it.isNotBlank() }
        ?: System.getProperty("starsea.api.key")
        ?.takeIf { it.isNotBlank() }
        ?: ""

    /**
     * 认为是「中文口令」的最大长度：口令都很短，超过这个长度多半是用户粘贴了一整段文案，
     * 不该拿它去打第三方接口（既能省一次请求，也少把无关正文发出去）。
     */
    const val MAX_COMMAND_LENGTH = 120
}
