# 参与贡献

欢迎提交 Issue 和 Pull Request。

## Issue

- 先搜索是否已有相同问题。
- 功能问题请写清平台与版本（如 Windows 11 x64 / Android 15，0.9.0.0）、预期与实际、最短复现步骤；可附脱敏截图。
- 不要粘贴真实 API Key、MCP 令牌、同步配对信息、数据库、备份、私人日程或本机敏感路径。
- 安全漏洞请按 [SECURITY.md](SECURITY.md) 私密报告。

## Pull Request

- 一个 PR 聚焦一个改动，说明动机、行为变化和实际做过的验证。
- 当前公开仓库不包含完整自动化测试源码和 CI；请写明你的构建方式与手动测试范围，不要以“应该可用”代替验证。
- UI 改动请检查浅色与深色，并在可能时附修改前后截图或说明。
- 数据库 schema 改动需包含迁移并保留旧用户数据；同步改动需考虑 Android 与 Windows 两端、协议版本和兼容性；AI 工具/提示词资源在两端需保持同步。
- 不要提交密钥、`keystore.properties`、keystore、数据库、日志、构建产物、APK/EXE/ZIP 或临时文件。

构建命令见 [docs/BUILDING.md](docs/BUILDING.md)，模块结构见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。提交贡献即表示你有权将其按本项目 [AGPL-3.0](LICENSE) 许可提供。
