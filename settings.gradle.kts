pluginManagement {
    repositories {
        // 国内镜像优先（dl.google.com 在部分网络不可直连）
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        maven("https://maven.aliyun.com/repository/central")
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/central")
        mavenCentral()
    }
}

rootProject.name = "YunX-FnOS"

// 只构建飞牛 fnOS 原生服务端（无 GUI、无 Docker）。
// 桌面版工程完整版见上游 https://github.com/tidain/YunX-Desktop
include(":server")
