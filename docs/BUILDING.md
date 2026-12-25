# 构建

Android 与 Windows 桌面是两个独立的 Gradle 工程。以下命令在对应目录执行；Windows PowerShell 用 `.\gradlew.bat`，Linux/macOS 用 `./gradlew`。

需要 **JDK 17**；Android 还需要 **Android SDK 35**。两个工程自带 Gradle 8.13 wrapper；首次构建要联网下载依赖。

## Android

```powershell
cd android
.\gradlew.bat :app:assembleDebug
```

- `compileSdk = 35`、`targetSdk = 35`、`minSdk = 26`（Android 8.0+）；AGP 8.7.3、Kotlin 2.0.21。
- SDK 通过 `ANDROID_HOME` / `ANDROID_SDK_ROOT` 或 `android/local.properties` 的 `sdk.dir` 指定。该文件不入库。
- debug APK 位于 `android/app/build/outputs/apk/debug/app-debug.apk`；也可以直接用 Android Studio 打开 `android/` 运行。
- Room schema 导出到 `android/app/schemas/`。改动数据库表结构或迁移时，请一并更新 schema 并保留旧数据迁移测试（在开发工作区）。

### release 构建与签名

```powershell
.\gradlew.bat :app:assembleRelease
```

在 `android/keystore.properties` 提供 `storeFile`、`storePassword`、`keyAlias`、`keyPassword` 时使用正式签名；否则回退为 debug 签名。`keystore.properties`、`*.jks`、`*.keystore` 已被忽略，不要提交密钥。当前公开 Release 的 APK 为 debug 签名，不同签名不能直接覆盖升级。

## Windows 桌面

```powershell
cd desktop
.\gradlew.bat :desktop:run
```

桌面端面向 Windows x64。默认使用 `%LOCALAPPDATA%\Quipo`；开发时建议指向隔离目录：

```powershell
$env:QUIPO_DATA_DIR = "$env:TEMP\quipo-dev-data"
.\gradlew.bat :desktop:run
```

构建运行镜像：

```powershell
.\gradlew.bat :desktop:createReleaseDistributable
```

Compose Desktop 会在 `desktop/desktop/build/` 下生成镜像；安装器/便携包还涉及 `jpackage`、WiX 等工具。正式发布包使用独立打包流程，仓库不包含签名证书。

## 说明

- 两个工程目录中的 wrapper 目前把 Gradle 下载地址指向腾讯镜像；如果无法访问，可临时改成本地已有的 Gradle 8.13 或官方 `services.gradle.org`。
- 不要提交 `build/`、`.gradle/`、APK/EXE/ZIP、数据库、日志、签名文件、`local.properties` 或 `keystore.properties`。
- 本仓库是精简的公开源码快照，当前不包含完整自动化测试和 CI。
