plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
    implementation(project(":sync"))
    implementation(project(":mcp"))
    // Windows DPAPI（Crypt32Util）用于本机凭据加密；其余功能只用 JDK。
    implementation("net.java.dev.jna:jna-platform:5.6.0")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
