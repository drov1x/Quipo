# 架构

Quipo 有两个独立的客户端工程：Android 应用与 Windows 桌面应用。两端各自使用本地 SQLite 和 Compose 界面，没有项目自建的云端后端；设备间通过可选的局域网同步交换数据。

## Android

Gradle 工程位于 `android/`，包含 `:app` 与 `:sync-core`。

| 模块 / 包 | 职责 |
|---|---|
| `app.quipo.ui`、`ScheduleViewModel` | 日程、视图、四象限、番茄钟、备忘、课表、统计、设置、AI 的界面与状态 |
| `app.quipo.domain`、`app.quipo.data` | 领域逻辑、Room/SQLite（`quipo.db`）、偏好、备份恢复与同步存储 |
| `app.quipo.sync`、`:sync-core` | 同步引擎、局域网发现/传输、HLC、操作、合并与 bundle |
| `app.quipo.ai` | AI 运行时、DeepSeek 接入、会话/凭据存储、工具执行与安全约束 |
| `app.quipo.notify`、`app.quipo.widget` | 提醒、通知与桌面小组件 |

Room schema 位于 `android/app/schemas/`；业务数据主要在应用私有目录。

## Windows 桌面

Gradle 工程位于 `desktop/`，模块依赖方向如下：

```text
:cli ───────▶ :core ──api──▶ :sync
:mcp ───────▶ :core
:ai ────────▶ :core、:sync、:mcp
:desktop ───▶ :core、:mcp、:ai
```

| 模块 | 职责 |
|---|---|
| `:sync` | HLC、sync op/bundle、合并器、同步引擎；局域网客户端/服务端、发现、共享目录与资源传输 |
| `:core` | 本地 SQLite 存储（`schedule.db`）、任务/重复、习惯、备忘、课表、番茄钟、提醒与统计模型 |
| `:mcp` | MCP 宿主、HTTP 服务与 stdio 桥、工具定义与 schema 校验、只读/写/删除工具、令牌、限流、幂等与审计 |
| `:ai` | AI 运行时、DeepSeek provider、系统提示、会话/图片存储、工具执行与凭据存储 |
| `:cli` | 复用 `:core` 的命令行入口 |
| `:desktop` | Compose Desktop 界面、窗口/托盘、提醒服务、白噪音、主题与 AI/MCP 设置 |

桌面端默认数据目录为 `%LOCALAPPDATA%\Quipo`，包含业务数据库、白噪音素材、同步相关文件、AI 本地数据与审计日志等。

## 数据与同步

- **本地数据**：Android 使用 Room（`quipo.db`），桌面使用 SQLite（`schedule.db`）。产品版本、数据库 schema、备份格式与同步 bundle 版本各自独立。
- **同步**：本机修改生成带 HLC 与字段级时间戳的操作；两端在显式配对后通过局域网或共享目录交换操作。合并时按字段比较时间戳，删除以墓碑参与比较；集合型打卡记录按既定规则合并。
- **边界**：备份是用户导出的文件，不等于同步；AI Key 不进备份或同步；同步范围可在设置中限制。

同步规则需要两端一致：修改一端时，要考虑另一端的兼容性、schema/协议版本和已有数据。相关实现位于 Android `app.quipo.sync`/`:sync-core` 与 Desktop `:sync`。

## AI 与 MCP

- 当前公开版本只接入 DeepSeek 官方 API，需要用户自行配置 Key。工具目录与权限文本在两端资源中各有副本，修改时需保持一致。
- AI 工具具有只读/读写边界；写入与删除等动作经过确认，并记录脱敏的本地审计日志。
- 桌面 MCP 为可选功能，可经本地 HTTP 或 stdio 桥供外部客户端使用；包含访问令牌、权限、限流、幂等与删除协调。关闭 MCP 不影响本地日程与同步。

密钥保存、数据外发与风险边界见 [PRIVACY.md](../PRIVACY.md) 与 [SECURITY.md](../SECURITY.md)。
