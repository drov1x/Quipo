plugins {
    kotlin("jvm")
    application
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

// 开发/独立运行 stdio 桥：`.\gradlew.bat :mcp:installDist` →
// `mcp/build/install/quipo-mcp/bin/quipo-mcp.bat`。
// 打包版仍由 `Quipo.exe --mcp-stdio` 进入桌面 Main 的同一桥逻辑；这里只方便本地联调。
application {
    applicationName = "quipo-mcp"
    mainClass.set("app.quipo.mcp.bridge.McpStdioBridgeMainKt")
    applicationDefaultJvmArgs = listOf("-Dfile.encoding=UTF-8")
}
