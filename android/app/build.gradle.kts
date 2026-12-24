import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

// 可选正式签名：仓库根目录放一个不跟踪的 keystore.properties
// （storeFile / storePassword / keyAlias / keyPassword，见 README），
// 有则 release 用正式签名；没有则回退 debug 签名，方便自用直装。
// 不生成、不提交任何 keystore 文件。
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}
val releaseKeystoreKeys = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
val hasReleaseKeystore = keystorePropertiesFile.exists() &&
    releaseKeystoreKeys.all { !keystoreProperties.getProperty(it).isNullOrBlank() }

android {
    namespace = "app.quipo"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.quipo"
        minSdk = 26
        targetSdk = 35
        // 版本号与 bundle 里 appVersion 对齐（SyncEngine 读 BuildConfig.VERSION_NAME）
        // 版本规则与更新记录见公开仓库根目录 CHANGELOG.md。
        versionCode = 12
        versionName = "0.9.0.0"
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                // storeFile 相对仓库根目录；也可写绝对路径
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // 有 keystore.properties → 正式签名；否则回退 debug 签名（自用直装，可覆盖 debug 包）
            signingConfig = if (hasReleaseKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            // R8 混淆 + 资源压缩；规则见 proguard-rules.pro，依赖库（Room/Compose/WorkManager/media3）自带 consumer rules
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        // SyncEngine 用 BuildConfig.VERSION_NAME 作为 bundle.appVersion
        buildConfig = true
    }

    testOptions {
        unitTests {
            // Robolectric：在 JVM 上跑真实 SQLite / Room / Android 组件的测试
            isIncludeAndroidResources = true
        }
    }
}

// Room schema 导出：app/schemas/<数据库全限定名>/<version>.json，供迁移测试与 review 使用。
// 对应 AppDatabase 的 exportSchema = true；改了表结构/迁移要一并提交新版本 schema。
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(project(":sync-core"))
    // Compose 1.8.3：拉伸 overscroll 在「新一次滚动周期」会接住当前拉伸位置（catch active stretch），
    // 松手回弹期间立刻反方向拖动可以马上跟手/操纵拉伸；1.7.5 会等回弹结束（见 docs/REVIEW-FIXES.md §8.2）。
    implementation(platform("androidx.compose:compose-bom:2025.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    // 生命周期感知的状态收集（collectAsStateWithLifecycle），与上面 lifecycle 版本保持一致
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.5")

    // 白噪音：多音轨同时播放（混音）
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-common:1.4.1")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // 后台同步兜底：WorkManager 周期任务（被系统限制时靠它补一轮）
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    // 同步生产落库路径（SqliteSyncStore / SyncEngine）目前只有 MemorySyncStore 的单测，
    // 这条路径的真实 SQLite 行为要用 Robolectric 在 JVM 上覆盖，见 app/src/test/.../sync
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
}
