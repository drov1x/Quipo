plugins {
    // 纯 JVM 模块：不依赖 Android，Windows/PC 端可以直接复用
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
