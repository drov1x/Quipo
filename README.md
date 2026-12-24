<div align="right">
  <img src="docs/assets/logo.png" width="88" alt="Quipo / 织时 Logo">
</div>

# Quipo（织时）

**本地优先的个人时间管理应用 —— Android + Windows 桌面。**

Quipo 把日程任务、日历视图、四象限、番茄钟、备忘与习惯、课表、统计放在同一个工作流里，并提供可选的 AI 助手、MCP 工具服务与局域网同步。两端各自使用本地 SQLite 保存数据，不依赖中心服务器或强制账号。

[下载 0.9.0.0 Beta](https://github.com/drov1x/Quipo/releases/tag/beta-release) · [架构说明](docs/ARCHITECTURE.md) · [从源码构建](docs/BUILDING.md) · [截图索引](docs/SCREENSHOTS.md)

## 界面预览

### Windows 桌面

| 浅色 · 我的一天 | 深色 · 我的一天 |
|:---:|:---:|
| ![Windows 浅色日程](docs/assets/screenshots/windows-light-agenda.webp) | ![Windows 深色日程](docs/assets/screenshots/windows-dark-agenda.webp) |
| **浅色 · 四象限** | **深色 · 番茄钟与白噪音** |
| ![Windows 浅色四象限](docs/assets/screenshots/windows-light-quadrant.webp) | ![Windows 深色番茄钟](docs/assets/screenshots/windows-dark-pomodoro.webp) |

### Android

| 浅色 · 日程（我的一天） | 深色 · 日程（我的一天） |
|:---:|:---:|
| ![Android 浅色日程](docs/assets/screenshots/android-light-agenda.webp) | ![Android 深色日程](docs/assets/screenshots/android-dark-agenda.webp) |
| **浅色 · 番茄钟** | **浅色 · 课表** |
| ![Android 浅色番茄钟](docs/assets/screenshots/android-light-pomodoro.webp) | ![Android 浅色课表](docs/assets/screenshots/android-light-timetable.webp) |

截图使用隔离的示例数据，详见[截图索引](docs/SCREENSHOTS.md)。

## 功能

- **日程与任务**：清单、优先级、子任务、截止时间、重复规则、提醒与完成记录；支持查找、回收站和备份导入导出。
- **多视图**：我的一天、全部日程、月视图、周/日时间轴；桌面端另有周时间轴、三日视图与月历摘要。
- **四象限**：按重要/紧急分区查看与整理待办，支持拖放与多选。
- **专注与白噪音**：绑定任务或自由专注的番茄钟、专注统计；Android 与桌面端均支持白噪音，桌面端提供场景库。
- **备忘、习惯与课表**：块式 Markdown 备忘、习惯打卡与统计、课程编辑、课表及节次设置。
- **统计**：完成率、趋势、时段热力、四象限结构等只读本地统计。
- **AI 助手与 MCP**：用户自行配置 DeepSeek API Key 后使用 AI 助手；桌面端可启用 MCP 服务，为外部客户端提供带权限、确认与审计的工具。AI 与 MCP 均为可选能力。
- **局域网同步**：显式配对后在本机所在局域网内双向同步，基于 HLC 与字段级合并；可设置同步内容范围。同步不等于备份，重要数据请另行导出备份。

## 下载

当前公开版本为 **0.9.0.0（Beta，预发布）**，完整说明、SHA-256 与安装步骤见 [GitHub Releases](https://github.com/drov1x/Quipo/releases/tag/beta-release)。

| 平台 | 文件 | 说明 |
|---|---|---|
| Android | [Quipo-0.9.0.0-android-release-debugsigned.apk](https://github.com/drov1x/Quipo/releases/download/beta-release/Quipo-0.9.0.0-android-release-debugsigned.apk) | Android 8.0+（API 26+）；当前为 **debug 签名**测试包 |
| Windows x64 | [Quipo-0.9.0.0-windows-x64-setup.exe](https://github.com/drov1x/Quipo/releases/download/beta-release/Quipo-0.9.0.0-windows-x64-setup.exe) | 每用户安装器，默认无需管理员权限；未做 Authenticode 签名 |
| Windows x64 | [Quipo-0.9.0.0-windows-x64-portable.zip](https://github.com/drov1x/Quipo/releases/download/beta-release/Quipo-0.9.0.0-windows-x64-portable.zip) | 便携版，解压后运行 `Quipo\Quipo.exe`；无需另装 Java |

> [!WARNING]
> 这是预发布 Beta：Android 包使用 debug 签名，Windows 安装器和程序未做代码签名，可能出现系统提示。不同签名的 Android 包不能直接覆盖升级。升级或换机前请先导出备份。当前限制见[已知限制](docs/KNOWN_LIMITATIONS.md)。

## 从源码运行

需要 **JDK 17**；构建 Android 还需要 Android SDK（compile/target SDK 35）。具体环境与打包说明见 [docs/BUILDING.md](docs/BUILDING.md)。

```bash
# Android（在 android/ 下）
./gradlew :app:assembleDebug
# Windows PowerShell 使用：.\gradlew.bat :app:assembleDebug

# Windows 桌面（在 desktop/ 下）
./gradlew :desktop:run
# Windows PowerShell 使用：.\gradlew.bat :desktop:run
```

Android debug APK 输出到 `android/app/build/outputs/apk/debug/app-debug.apk`。桌面端目前面向 Windows x64；发布包由独立的签名/打包流程产出，源码构建不包含签名密钥。

## 项目结构

```text
android/   # :app 与 :sync-core；Kotlin、Jetpack Compose、Room/SQLite
desktop/   # :sync、:core、:mcp、:ai、:cli、:desktop；Kotlin/JVM、Compose Desktop
docs/      # 架构、构建、验证、限制与截图说明
```

更完整的模块依赖、数据边界和同步/AI 设计见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

## 数据与隐私

Quipo 是本地优先应用：日程、习惯、备忘、课表与统计保存在本机 SQLite；没有内置遥测、广告或崩溃上报 SDK。仅当你主动使用相关功能时，数据才会离开本机：

- 启用 AI 助手的对话或测试时，相关消息、附件及工具上下文会发送给你配置的模型服务（当前支持 DeepSeek）；
- 局域网同步只在你显式配对并启用后发生；
- 桌面 MCP 服务供你授权的客户端访问本机数据。

API Key 在本机加密保存，不写入备份。详见 [PRIVACY.md](PRIVACY.md)。

## 文档

| 文档 | 内容 |
|---|---|
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | 模块职责、数据流、同步与 AI/MCP 边界 |
| [docs/BUILDING.md](docs/BUILDING.md) | 环境、构建、运行与 Android 签名说明 |
| [docs/TESTING.md](docs/TESTING.md) | 当前公开快照的验证范围与手动检查建议 |
| [docs/KNOWN_LIMITATIONS.md](docs/KNOWN_LIMITATIONS.md) | Beta 限制、打包状态与已知问题 |
| [docs/SCREENSHOTS.md](docs/SCREENSHOTS.md) | README 截图的来源、规格与展示注意 |
| [PRIVACY.md](PRIVACY.md) | 本地数据、AI、同步与 MCP 的隐私边界 |
| [SECURITY.md](SECURITY.md) | 私密报告安全问题的方式与范围 |
| [CONTRIBUTING.md](CONTRIBUTING.md) | 如何提交 issue、改动与验证信息 |

## 许可证

Quipo 以 **GNU Affero General Public License v3.0（AGPL-3.0）** 发布，完整条款见 [LICENSE](LICENSE)。第三方依赖与素材遵循各自许可。
