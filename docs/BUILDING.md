# 从源码构建

Android 与 Windows 桌面是两个独立 Gradle 工程，可以分别构建。本文命令以 Windows PowerShell 为例；Linux/macOS 将 `.\gradlew.bat` 换为 `./gradlew`。

## 1. 通用环境

- **JDK 17**（两端都使用 Java/Kotlin 17 target）。
- 可访问 Maven 仓库的网络（首次构建会下载依赖）。
- Git 与常用终端。Android Studio / IntelliJ IDEA 可选，不是命令行构建必需。
- Gradle 不需单独安装：两个目录都有 wrapper，版本为 **Gradle 8.13**。

仓库中的 wrapper 当前把 `distributionUrl` 指向腾讯镜像。若你的网络无法访问该镜像，可临时改用官方下载地址 `https://services.gradle.org/distributions/gradle-8.13-bin.zip`，或使用本机已有的同版本 Gradle；不建议把本机路径写入提交。

## 2. Android

### 环境

- Android SDK Platform **35**（`compileSdk = 35`；`minSdk = 26`，`targetSdk = 35`）。
- Android Gradle Plugin 8.7.3、Kotlin 2.0.21、Compose 编译器插件与 KSP 由构建脚本/版本目录管理。
- 让 Gradle 找到 SDK：设置 `ANDROID_HOME` / `ANDROID_SDK_ROOT`，或由 Android Studio 生成不入库的 `android/local.properties`。Windows 路径示例（按你的 SDK 实际位置修改）：

```properties
sdk.dir=C\:\\Users\\<you>\\AppData\\Local\\Android\\Sdk
```

### 调试构建

```powershell
cd android
.\gradlew.bat :app:assembleDebug
```

产物通常位于 `android\app\build\outputs\apk\debug\app-debug.apk`。可以用 `adb install -r` 安装到模拟器或自己的测试机，或直接用 Android Studio 打开 `android/` 运行 `app`。

### release 构建与签名

```powershell
.\gradlew.bat :app:assembleRelease
```

`android/app/build.gradle.kts` 会在 `android/keystore.properties` 存在且四项齐全时使用正式签名；否则**回退为 debug 签名**以方便自用直装。`keystore.properties` 的字段为：

```properties
storeFile=相对 android/ 的 keystore 路径
storePassword=你的密码
keyAlias=你的别名
keyPassword=你的密码
```

`keystore.properties`、`*.jks`、`*.keystore` 已被 `.gitignore` 排除。请勿把密钥或密码发到 issue、PR 或 Release。更换签名后旧包不能直接覆盖升级：先导出备份，卸载旧包，再在空库导入。公开 Release 的 APK 是 debug 签名包，详细情况以 Release 页为准。

### 数据与数据库 schema

Android 应用数据位于应用私有目录（数据库名 `quipo.db`）。Room schema 导出目录为 `android/app/schemas/app.quipo.data.AppDatabase/`。改动实体或迁移时保留/更新 schema JSON；验证时优先用模拟器或隔离测试数据，不要拿真实个人数据库做迁移试验。

## 3. Windows 桌面

### 环境

- Windows x64 + JDK 17；当前发布配置与打包目标面向 Windows。
- 桌面界面使用 Compose Desktop 1.7.3（Kotlin 2.0.21）。
- 独立安装器/便携包还涉及 JDK 自带的 `jpackage` 与 WiX 等工具；普通源码运行不需要先安装 jpackage。

### 直接运行

```powershell
cd desktop
.\gradlew.bat :desktop:run
```

默认会使用当前用户的 `%LOCALAPPDATA%\Quipo` 数据目录。开发时建议指向独立的空/测试目录，避免碰到个人数据（PowerShell）：

```powershell
$env:QUIPO_DATA_DIR = "$env:TEMP\quipo-dev-data"
.\gradlew.bat :desktop:run
```

退出该终端会话后环境变量不保留。也可以在 Java/应用启动参数里用 `-Dsm.dataDir=…` 指定隔离目录；应用数据格式不要把测试库提交到仓库。

### 构建 app image

```powershell
.\gradlew.bat :desktop:createReleaseDistributable
```

Compose Desktop 会在 `desktop/desktop/build/compose/` 下生成运行镜像（以 Gradle 实际输出为准）。生成 Windows 安装器可用 Compose Desktop 的对应打包任务；首次打包可能需要 WiX 工具。正式发布的带目录选择/快捷方式修复安装器与便携 ZIP 由发布流程另行封装，源码不包含签名证书或发布脚本。若打包工具下载失败，先按 Gradle/Compose Desktop 的错误确认缺少的组件，不要将离线缓存或构建目录提交。

### 单独编译所有模块

```powershell
.\gradlew.bat :core:classes :sync:classes :mcp:classes :ai:classes :cli:classes :desktop:classes
```

## 4. 常见问题

| 现象 | 检查 |
|---|---|
| Android 找不到 SDK | 设置 `ANDROID_HOME` 或 `android/local.properties` 的 `sdk.dir`；不要把该文件提交 |
| `Unsupported class file major version` | 确认 `java -version` 为 17，`JAVA_HOME` 指向 JDK 17 |
| Gradle wrapper 下载失败 | 检查网络/代理，或按上文调整 wrapper 镜像；不要提交本机下载缓存 |
| Windows 打包失败 | 先只运行 `:desktop:run` 验证源码；再检查 JDK 17、jpackage、WiX 与工具下载是否可用 |
| 桌面启动后数据不对 | 检查是否设置了隔离数据目录；默认目录是 `%LOCALAPPDATA%\Quipo` |

发布状态与已知限制见 [KNOWN_LIMITATIONS.md](KNOWN_LIMITATIONS.md)；验证建议见 [TESTING.md](TESTING.md)。
