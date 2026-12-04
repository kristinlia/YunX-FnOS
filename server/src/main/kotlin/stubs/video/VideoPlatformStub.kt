package com.yunx.app.data.network.video

/**
 * 视频解析平台枚举的唯一用途，是给「按平台设置线程数」「备份恢复时校验平台名」提供取值。
 * 真正的解析器（JCEF 依赖）在服务端被整体裁掉，这里保留同名的精简枚举。
 */
enum class VideoPlatform(val displayName: String) {
    BILIBILI("哔哩哔哩"),
    DOUYIN("抖音"),
    KUAISHOU("快手"),
    WEIBO("微博"),
    XHS("小红书"),
    ACFUN("AcFun"),
    PIXIV("Pixiv");

    companion object {
        fun fromName(name: String?): VideoPlatform? =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }
}
