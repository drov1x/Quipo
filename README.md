<p align="center">
  <img src="docs/assets/logo.png" width="76" alt="Quipo 织时 Logo">
</p>

<h1 align="center">Quipo · 织时</h1>

<p align="center">
  <b>本地优先的个人时间管理应用，支持 Android 与 Windows。</b><br>
  日程、任务、专注、习惯、课表与统计集中在一处，数据保存在本机。
</p>

<p align="center">
  <a href="https://github.com/drov1x/Quipo/releases/tag/beta-release"><img alt="Android 8+" src="https://img.shields.io/badge/Android-8%2B-12A594?style=flat-square&logo=android&logoColor=white&labelColor=173F35"></a>
  <a href="https://github.com/drov1x/Quipo/releases/tag/beta-release"><img alt="Windows x64" src="https://img.shields.io/badge/Windows-x64-12A594?style=flat-square&logo=windows&logoColor=white&labelColor=173F35"></a>
  <a href="LICENSE"><img alt="License AGPL-3.0" src="https://img.shields.io/badge/License-AGPL--3.0-12A594?style=flat-square&labelColor=173F35"></a>
</p>

<p align="center">
  <a href="https://github.com/drov1x/Quipo/releases/tag/beta-release"><img alt="下载 0.9.0.0 Beta" src="https://img.shields.io/badge/GitHub_Releases-Download_0.9.0.0_Beta-12A594?style=for-the-badge&logo=github&logoColor=white&labelColor=173F35"></a>
</p>

<p align="center">
  <sub>当前为 Beta：Android 使用 debug 签名，Windows 安装器与程序未签名，可能出现系统提示。详见 <a href="https://github.com/drov1x/Quipo/releases/tag/beta-release">Release</a>。</sub>
</p>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/readme/overview-dark.webp">
    <img src="docs/assets/readme/overview-light.webp" alt="Quipo 界面总览：Windows 桌面端、Android 日程与番茄钟" width="100%">
  </picture>
</p>

## 功能

### 日程与视图

我的一天、全部、月、周、日与桌面端的周时间轴、三日视图，围绕同一份日程切换。四象限按重要/紧急分区，支持拖放与多选整理。

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/readme/feature-views-dark.webp">
  <img src="docs/assets/readme/feature-views-light.webp" alt="Android 月视图、周视图与日视图" width="100%">
</picture>

### 专注与白噪音

番茄钟可以绑定一条日程，也可以自由专注；Android 与桌面端都支持白噪音。专注记录汇总为今日、本周与近 28 天统计，包含趋势、时段分布和任务排行。

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/readme/feature-focus-dark.webp">
  <img src="docs/assets/readme/feature-focus-light.webp" alt="Windows 与 Android 番茄钟、白噪音和专注统计" width="100%">
</picture>

### 备忘、习惯与课表

习惯打卡、Markdown 备忘和课程表各有完整编辑页；课表会出现在日程里。配合提醒与统计，从当天的安排到每周的回顾都在一个应用中完成。

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/readme/feature-rhythm-dark.webp">
  <img src="docs/assets/readme/feature-rhythm-light.webp" alt="Android 课表与 Windows 备忘、习惯打卡" width="100%">
</picture>

## 更多功能

- **提醒与桌面集成**：日程、习惯、备忘、番茄钟结束与上课提醒；Windows 支持系统托盘常驻，Android 提供桌面小组件与通知。
- **主题**：浅色、深色或跟随系统，可切换主题色。
- **本地数据**：SQLite 存储；支持查找、回收站（保留 30 天）与备份导出/导入。Android 的备份恢复仅针对空库。
- **局域网同步**：显式配对后双向同步，可限制同步的数据范围，需要两台设备网络互通。同步不等于备份。
- **可选 AI 与 MCP**：自行配置 DeepSeek API Key 后使用内置 AI 助手；桌面端可启用 MCP 服务，内置只读/读写权限、写入确认、限流与审计。

## 安装

当前版本为 **0.9.0.0（Beta）**；SHA-256、安装与卸载说明、已知事项见 [GitHub Releases](https://github.com/drov1x/Quipo/releases/tag/beta-release)。

- **Android 8.0+**：下载 [APK](https://github.com/drov1x/Quipo/releases/download/beta-release/Quipo-0.9.0.0-android-release-debugsigned.apk)。当前为 debug 签名包，不同签名无法直接覆盖升级。
- **Windows x64（安装器）**：[setup.exe](https://github.com/drov1x/Quipo/releases/download/beta-release/Quipo-0.9.0.0-windows-x64-setup.exe)。按当前用户安装，默认无需管理员权限；未做 Authenticode 签名。
- **Windows x64（便携版）**：[portable.zip](https://github.com/drov1x/Quipo/releases/download/beta-release/Quipo-0.9.0.0-windows-x64-portable.zip)。解压后运行 `Quipo\Quipo.exe`，无需安装或另装 Java。

<details>
<summary><b>从源码构建</b></summary>
<br>

需要 **JDK 17**；构建 Android 还需要 Android SDK 35。签名密钥与构建产物不在仓库内。

```bash
# Android（android/ 目录）
./gradlew :app:assembleDebug

# Windows 桌面（desktop/ 目录）
./gradlew :desktop:run
```

Windows PowerShell 使用 `.\gradlew.bat`。环境、release 构建、签名配置与打包说明见 [docs/BUILDING.md](docs/BUILDING.md)。

</details>

<details>
<summary><b>常见问题</b></summary>
<br>

- **不用 AI 或同步也能用吗？** 能。日程、任务、专注、备忘、习惯、课表与统计都在本机运行；AI 需要自行配置 DeepSeek API Key，MCP 需要主动启用。
- **同步和备份有什么区别？** 同步在已配对设备之间双向交换修改，需要设备和网络可用；备份是你主动导出的文件，可离线保存。请定期备份。
- **为什么系统可能提示风险？** Android 当前为 debug 签名测试包，Windows 安装器与程序未做代码签名，可能触发 SmartScreen。请先核对 Release 页的文件名与 SHA-256。
- **数据存在哪里？** Android 在应用私有目录；Windows 默认在 `%LOCALAPPDATA%\Quipo`。卸载 Windows 程序不会删除该数据目录；AI Key 加密保存在本机，不写入备份。
- **支持哪些平台？** 当前发布面向 Android 手机（8.0+）与 Windows x64 桌面，未提供 Android 平板专项适配、macOS 或 Linux 安装包。

</details>

## 隐私与风险提示

Quipo 不需要账号，核心数据保存在本机，应用不包含遥测、广告或崩溃上报 SDK。使用可选功能时数据才会离开设备：AI 请求会发送到你配置的模型服务（当前支持 DeepSeek）；局域网同步需要显式配对；桌面 MCP 需要你启用并授权。

AI 输出与工具调用可能出错；重要数据请先备份，升级或更换签名前尤其如此。详见 [PRIVACY.md](PRIVACY.md) 与 [SECURITY.md](SECURITY.md)。

## 开发与文档

`android/` 包含 `:app` 和 `:sync-core`；`desktop/` 包含 `:sync`、`:core`、`:mcp`、`:ai`、`:cli`、`:desktop`。模块依赖、数据存储、同步与 AI/MCP 见 [架构说明](docs/ARCHITECTURE.md)。

[构建与打包](docs/BUILDING.md) · [参与贡献](CONTRIBUTING.md)

## 许可证

代码以 [GNU AGPL-3.0](LICENSE) 发布；第三方依赖与素材遵循各自许可。
