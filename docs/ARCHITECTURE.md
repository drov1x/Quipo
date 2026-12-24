# Quipo 架构说明

Quipo 有两个独立的客户端工程：`android/` 是 Kotlin + Jetpack Compose 的 Android 应用，`desktop/` 是 Kotlin/JVM + Compose Desktop 的 Windows 桌面应用。两端各自拥有本地数据库和界面，不共享运行进程，也没有项目自建的云服务；可选功能通过局域网同步或外部模型/MCP 连接展开。

本文描述公开源码快照中的主要模块与边界。具体类名可在对应目录继续阅读。

## 1. 总体形态

```text
Android 应用（android/）                 Windows 桌面（desktop/）
┌────────────────────────────┐          ┌──────────────────────────────────────────┐
│ Compose UI / ViewModel     │          │ :desktop — Compose UI、窗口/托盘/通知     │
│ Reminder / Widget / 后台   │          │     │                                      │
│ AI 运行时与应用内工具      │          │     ├── :core ── :sync（同步原语/传输）  │
│ Room / SQLite              │          │     ├── :mcp  ── :core                   │
│ :sync-core                 │          │     ├── :ai   ── :core、:sync、:mcp      │
└─────────────├──────────────┘          │     └── :cli  ── :core                   │
              │                         │ SQLite / 本地文件（schedule.db 等）       │
              │ 可选：配对后的局域网同步 │                                          │
              └─────────────────────────┴──────────────────────────────────────────┘
                         可选：DeepSeek API / 外部 MCP 客户端
```

`android/` 与 `desktop/` 均可用各自的 Gradle wrapper 独立构建。Android 工程的根项目只包含 `:app` 和 `:sync-core`；桌面工程包含六个模块。

## 2. Android 模块

| 模块 / 包 | 职责 |
|---|---|
| `:app` | 应用入口 `app.quipo.MainActivity`、Compose UI、页面状态 `ScheduleViewModel`、提醒、桌面组件等 |
| `app.quipo.ui` | 日程、月/周/日视图、四象限、番茄钟、备忘/习惯、课表、统计、设置、AI 等界面及主题组件 |
| `app.quipo.domain` | 任务、重复规则、习惯、备忘摘要、统计、课表等领域逻辑 |
| `app.quipo.data` | Room 数据库、DAO、偏好（含同步设置）、备份/恢复与同步数据适配 |
| `app.quipo.sync` | Android 侧同步引擎、局域网发现/传输、共享目录、配对与资源同步 |
| `:sync-core` | 与 `:app` 分开的同步核心逻辑：HLC、操作、合并、bundle 格式 |
| `app.quipo.notify` | 本地提醒调度、通知渠道与系统通知集成 |
| `app.quipo.widget` | Android 桌面小组件 |
| `app.quipo.ai` | AI 运行时、DeepSeek provider、会话/凭据存储、工具执行、权限与安全约束 |

Android 入口是单 Activity 的 Compose 应用；`ScheduleViewModel` 汇总数据库流并计算统计快照，各页面通过 Compose 状态消费。提醒、同步后台任务和桌面组件在 UI 进程之外沿用同一份本地数据。

### 存储

- 业务数据在应用私有目录的 Room/SQLite 数据库 `quipo.db`。表结构版本通过 Room migration 管理；已导出的 schema 位于 `android/app/schemas/app.quipo.data.AppDatabase/`。
- 主题、底部栏、同步设置与配对信息等保存在应用私有偏好文件；白噪音场景、封面、AI 会话/图片、AI Key 密文也在应用私有目录。
- 备份是独立的导出格式，包含产品版本与数据 schema 版本；**备份导入不是同步**，Android 的恢复流程针对空库。

当前公开快照的 Room schema 版本为 **20**，产品版本为 `0.9.0.0`。产品版本、数据库 schema、备份 schema 与同步 bundle 版本是不同概念，升级时不要混用。

## 3. Desktop 模块

桌面端是 Kotlin/JVM 17 工程，`settings.gradle.kts` 包含 `:core`、`:sync`、`:cli`、`:desktop`、`:mcp`、`:ai`。依赖方向如下（来自各模块的 `build.gradle.kts`）：

```text
:cli ───────▶ :core ──api──▶ :sync
:mcp ───────▶ :core
:ai ────────▶ :core、:sync、:mcp
:desktop ───▶ :core、:mcp、:ai
```

| 模块 | 职责与代表内容 |
|---|---|
| `:sync` | 无其他本地模块依赖的同步基础：`Hlc`、`SyncOp`、`Bundle`、`Merger`/`SyncMerger`、`SyncEngine`；`lan/` 下是局域网客户端/服务端、发现、地址/加密、资源传输，另有共享目录同步 |
| `:core` | 领域与本地存储：`Store` 读写 SQLite、任务/重复/习惯/备忘/课表/番茄钟/提醒模型与规划、调色板，以及同步在桌面侧的存储适配 |
| `:mcp` | 桌面 MCP 宿主与协议：工具目录、schema 校验、只读/写/删除工具、HTTP 服务、stdio 桥、访问令牌、限流、幂等与审计 |
| `:ai` | AI 运行时：DeepSeek provider、对话模型与 session/image 存储、agent 调度、system prompt 构建、工具执行桥、凭据存储 |
| `:cli` | 命令行入口（`app.quipo.cli.Main`），复用 `:core` 的本地存储与同步能力 |
| `:desktop` | Compose Desktop 界面、窗口/托盘、提醒服务、主题、白噪音、AI 页面、MCP 设置等；入口为 `app.quipo.desktop.MainKt` |

桌面端默认数据目录是 `%LOCALAPPDATA%\Quipo`，业务库为 `schedule.db`。开发/隔离数据还可以通过数据目录选项或 `QUIPO_DATA_DIR` 指向别处。数据目录下还可能包含白噪音素材库、共享同步目录、AI 会话和审计日志等本地文件。

## 4. 同步模型

两端的同步不依赖中心服务器。核心思路：

1. 本机发生可同步的数据修改时产生同步操作；操作携带 **HLC（混合逻辑时钟）** 与字段级时间戳。
2. 设备可走局域网发现/按地址连接，或通过共享目录交换 bundle。局域网配对会建立设备间共享密钥；配对不是默认开启的。
3. 两端以 HLC 比较先后，整行或逐字段取较新的版本；删除以墓碑参与比较并保留清理窗口。集合型记录（如习惯打卡）按既定规则合并。
4. 用户可限定同步的数据范围；设置、主题等与用户数据分别管理。白噪音等资源也有独立的设备间传输路径。
5. 同步引擎接收远端操作后落本地库，UI 通过本地响应式状态更新。

相关实现入口：

- Android：`android/sync-core/src/main/kotlin/`，`android/app/src/main/java/app/quipo/sync/`。
- Desktop：`desktop/sync/src/main/kotlin/app/quipo/sync/`（`engine/`、`lan/` 及合并器）。

修改同步语义时，需要同时考虑两端、bundle/schema 版本、已有数据迁移和未完成旧版本 peer 的兼容性；不能只改一侧的合并器。同步不是备份，无法替代用户导出备份。

## 5. AI 助手与 MCP

AI 与 MCP 都是可选功能，不参与本地日程的核心读写路径。

### 内置 AI

- 当前公开版本使用 **DeepSeek 官方 API**，由用户在应用内提供自己的 API Key。
- Android 的 `app.quipo.ai`（含 `agent`、`tool` 等子包及 `AiRuntime`）与桌面 `:ai` 的 `AiRuntime`、`AgentRunner`、`AiToolExecutor` 负责会话、模型请求和工具调用。
- 工具目录和权限文本按 canonical 定义落地到两端资源中（例如 `android/app/src/main/resources/ai-contract/v1/` 与 `desktop/mcp/src/main/resources/app/quipo/mcp/canonical/`）。修改工具或提示词时，两端与资源副本必须保持一致。
- AI 工具具有只读/读写权限边界；写入、删除等高风险动作经过确认。工具调用记录写入本地审计日志（JSONL），记录本身不含密钥或完整正文。

### Desktop MCP

- `:mcp` 既可以作为桌面内的 MCP host，也提供 `McpStdioBridgeMain` 供外部 MCP 客户端启动 stdio 桥接。
- 外部访问使用本地 HTTP 端点、访问令牌与权限模式；服务包含 schema 校验、限流、幂等缓存、删除协调和 `mcp-audit.jsonl` 审计。
- MCP 关闭或没有客户端连接时，不影响桌面端的日程、提醒、同步与界面功能。

更详细的密钥保存与数据流见 [PRIVACY.md](../PRIVACY.md) 和 [SECURITY.md](../SECURITY.md)。

## 6. 安全与信任边界

- **本机**：本地数据库和文件是主要数据源；AI Key 在 Android 使用 Android Keystore 派生密钥做 AES-GCM 文件加密，在 Windows 使用当前用户的 DPAPI 加密文件并尽量收紧 ACL。Key 不参与备份或同步。
- **模型服务**：只有用户主动发起的 AI 请求（包括测试连接/模型请求）会发送必要的消息、附件和工具上下文到模型服务方。模型输出不被当作可信指令；工具执行仍经过本机权限与参数校验。
- **局域网**：只有配对并启用的设备才交换数据；配对码有有效期，配对后保存设备密钥与地址。局域网发现会在本地网络广播存在与地址，不能发现时可按 IP:端口配对。
- **外部 MCP 客户端**：可读取或修改被授权的本机数据，范围由服务开关、权限模式、令牌和确认决定。不要将访问令牌或已配对数据交给不可信客户端。
- **发布包**：当前 APK/Windows 包签名状态和限制见 [KNOWN_LIMITATIONS.md](KNOWN_LIMITATIONS.md)。

## 7. 目录导航

```text
android/
  app/                 # Android 应用、资源、Room schema
    src/main/java/app/quipo/{ai,data,domain,notify,sync,ui,widget}/
    src/main/res/       # 图标、主题等
  sync-core/           # 同步核心（HLC、op、bundle、merge）
desktop/
  sync/  core/  mcp/  ai/  cli/  desktop/
    src/main/kotlin/app/quipo/…
  desktop/src/main/resources/  # 桌面图标等
docs/                  # 本目录：架构、构建、验证、限制、截图索引
```

## 8. 改动时的基本原则

- 数据 schema 变更必须提供向前迁移并保留旧用户数据；Room schema JSON 随代码提交。
- 不修改异步/同步路径的字段语义而不同时更新合并规则；同步与备份的格式版本各自维护。
- 不要把用户数据、API Key、keystore、更新包或打包产物提交到仓库。
- 涉及 UI/数据流的行为调整，应在发布说明与相应文档中说明影响范围。
- 当前公开仓库是精简的源码快照：构建可复现，但不包含完整开发测试树或 CI；验证建议见 [TESTING.md](TESTING.md)。
