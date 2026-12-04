// 飞牛 fnOS 原生服务端模块。
//
// 复用 core 目录里**没有 GUI 依赖**的数据层源码（网络、下载、数据库、凭证），
// 自己提供 HTTP 接口与网页界面，最终打包成"内嵌 Linux JRE + 启动脚本"的原生 FPK，
// 不依赖 Docker。
//
// 与桌面版（见上游仓库）的差别：
//  1. 不带 Compose / JavaFX / JCEF —— 那三样在无头 Linux 上跑不了；
//  2. sqlite 用官方全平台 jar（桌面版用的是裁剪过的 Windows-only 包）；
//  3. 平台相关能力（剪贴板、托盘、Toast、唤醒、文件选择、ffmpeg 定位）用 server 侧的空实现替换。

plugins {
    kotlin("jvm")
    application
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.json:json:20240303")
    // 官方包含 Linux x86_64 原生库（桌面版用的是裁剪版，只有 Windows）
    implementation("org.xerial:sqlite-jdbc:3.47.1.0")
    // DASH 合轨 / MP4 重封装
    implementation("org.mp4parser:muxer:1.9.56") {
        exclude(group = "junit", module = "junit")
    }
    implementation("org.apache.commons:commons-compress:1.27.1")

    testImplementation(kotlin("test"))
}

sourceSets {
    main {
        // 共享数据层：core 目录只保留服务端需要的部分，桌面 UI / JCEF / Windows 专属实现已移除
        kotlin.srcDir("../core/src/main/kotlin")
    }
}

application {
    mainClass.set("com.yunx.app.server.ServerMainKt")
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
}

tasks.withType<Test> {
    useJUnit()
}

// 单文件可执行 jar：java -jar yunx-server.jar 直接跑，不依赖 classpath 拼装
tasks.register<Jar>("fatJar") {
    group = "build"
    description = "打包成单文件可执行 jar（含全部依赖）"
    archiveBaseName.set("yunx-server")
    archiveVersion.set("")
    archiveClassifier.set("")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes["Main-Class"] = "com.yunx.app.server.ServerMainKt"
        attributes["Implementation-Title"] = "YunX Server (fnOS)"
    }
    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)
    // 只解压依赖，别把目录条目也 zipTree 进来（否则会撞 "duplicate entry: META-INF/"）
    from({
        configurations.runtimeClasspath.get()
            .filter { it.name.endsWith(".jar") }
            .map { zipTree(it) }
    })
    exclude(
        "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA",
        "META-INF/versions/9/module-info.class",
        "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/DEPENDENCIES"
    )
    // sqlite-jdbc 自带全平台原生库（24MB）；x86_64 的飞牛只需要 Linux/x86_64 这一份
    exclude(
        "org/sqlite/native/FreeBSD/**",
        "org/sqlite/native/Linux-Android/**",
        "org/sqlite/native/Linux-Musl/**",
        "org/sqlite/native/Mac/**",
        "org/sqlite/native/Windows/**",
        "org/sqlite/native/Linux/aarch64/**",
        "org/sqlite/native/Linux/arm/**",
        "org/sqlite/native/Linux/armv6/**",
        "org/sqlite/native/Linux/armv7/**",
        "org/sqlite/native/Linux/ppc64/**",
        "org/sqlite/native/Linux/riscv64/**",
        "org/sqlite/native/Linux/x86/**"
    )
}
