plugins {
    kotlin("jvm")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
    // MCP 宿主/协议/只读工具与桌面数据适配（P0 只读）
    implementation(project(":mcp"))
    // 内置 AI 助手：运行时、DeepSeek provider、会话/图片存储（UI 只依赖它的门面）
    implementation(project(":ai"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    // javax.sound 只认 wav/aiff，白噪音素材是 mp3，靠这个 SPI 补上解码
    implementation("com.googlecode.soundlibs:mp3spi:1.9.5.4")
    // 同理，森林/河流 有几条是 flac
    implementation("org.jflac:jflac-codec:1.5.2")
    // jflac 用 slf4j 打日志，没有实现类会在控制台刷警告
    implementation("org.slf4j:slf4j-nop:1.7.36")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

compose.desktop {
    application {
        mainClass = "app.quipo.desktop.MainKt"
        jvmArgs += listOf("-Dfile.encoding=UTF-8")

        nativeDistributions {
            packageName = "Quipo"
            // Compose 的 Windows 版本校验只接受 3 段数字（MAJOR.MINOR.BUILD）。
            // 对外版本是 0.9.0.0；安装器的 4 段数字版本由发布流程直接传给 jpackage。
            packageVersion = "0.9.0"
            // sqlite-jdbc 需要 JDBC（java.sql）；jlink 默认不会打入，缺了会 "Failed to launch JVM"。
            // MCP 宿主用 JDK HttpServer（jdk.httpserver），stdio 桥客户端用 HttpClient（java.net.http）。
            modules("java.sql", "jdk.httpserver", "java.net.http")
            windows {
                iconFile.set(project.file("src/main/resources/icon/app.ico"))
                // per-user 安装（免管理员）+ 开始菜单/桌面快捷方式。
                perUserInstall = true
                shortcut = true
                menu = true
                menuGroup = "Quipo"
                // 不要目录选择页，安装位置固定。
                dirChooser = false
                // 相对路径由 jpackage 解析到 %LOCALAPPDATA%\QuipoApp；
                // 绝不能落进数据目录 %LOCALAPPDATA%\Quipo（卸载会连带删数据）。
                // 注意：jpackage 的 per-user 安装对多级目录（如 Programs\Quipo）会触发
                // WiX ICE64（中间目录不在 RemoveFile 表），所以这里用单段独立目录名。
                installationPath = "QuipoApp"
                // 固定 upgrade UUID：以后发版复用，安装器才能识别升级而不是并存。
                upgradeUuid = "c4284173-eb19-4b9f-8519-9fa35614dac6"
            }
        }

        // 本机打包环境访问不到 WiX 下载源，且 release ProGuard 对 Compose/音频 SPI 的可选项
        // 会报 unresolved references；便携版发布先关闭 ProGuard，保证包内行为与测试一致。
        buildTypes.release.proguard {
            isEnabled = false
        }
    }
}
