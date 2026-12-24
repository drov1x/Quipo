# 截图索引

README 与文档使用 8 张精选截图，存放在 `docs/assets/screenshots/`。它们来自 0.9.0.0 的隔离示例数据截图，仅做了等比缩小与 WebP 压缩，以便减小仓库体积；没有裁切、拼接或内容重绘。完整全尺寸截图存档不随本次文档提交。

## README 用图

| 文件 | 平台 / 主题 | 页面 | 输出尺寸 |
|---|---|---|---:|
| [`windows-light-agenda.webp`](assets/screenshots/windows-light-agenda.webp) | Windows · 浅色 | 日程 · 我的一天 | 1600 × 1019 |
| [`windows-dark-agenda.webp`](assets/screenshots/windows-dark-agenda.webp) | Windows · 深色 | 日程 · 我的一天 | 1600 × 1019 |
| [`windows-light-quadrant.webp`](assets/screenshots/windows-light-quadrant.webp) | Windows · 浅色 | 四象限 | 1600 × 1019 |
| [`windows-dark-pomodoro.webp`](assets/screenshots/windows-dark-pomodoro.webp) | Windows · 深色 | 番茄钟（含统计与白噪音播放条） | 1600 × 1019 |
| [`android-light-agenda.webp`](assets/screenshots/android-light-agenda.webp) | Android · 浅色 | 日程 · 我的一天 | 540 × 1200 |
| [`android-dark-agenda.webp`](assets/screenshots/android-dark-agenda.webp) | Android · 深色 | 日程 · 我的一天 | 540 × 1200 |
| [`android-light-pomodoro.webp`](assets/screenshots/android-light-pomodoro.webp) | Android · 浅色 | 番茄钟 | 540 × 1200 |
| [`android-light-timetable.webp`](assets/screenshots/android-light-timetable.webp) | Android · 浅色 | 课表 | 540 × 1200 |

品牌图 [`assets/logo.png`](assets/logo.png) 是最终 Logo 的 256 × 256 文档用副本；Android/Windows 的正式图标资源在各自构建目录中。

## 截图条件

- **Android**：`ai-ui-test` 手机 AVD（Pixel 6，Android 15 / API 35），1080 × 2400、420 dpi；应用内中文、字体缩放 100%。浅色与深色通过系统夜间模式切换后分别重拍。数据来自清空后的模拟器应用库：导入 PC 端数据库快照的白噪音与业务数据（任务 39、子任务 19、清单 5、习惯 8、备忘 11、课程 14、番茄贡献 18 等）；未导入真实 AI 凭据或同步密钥。
- **Windows**：0.9.0.0 release app-image，通过桌面包的真实应用窗口截图，原始窗口图 1711 × 1090；浅色/深色由仅用于截图的显示覆盖切换。数据是 PC 数据库的隔离副本 + 白噪音素材副本；未复制真实 AI Key 或同步密钥，原始 `%LOCALAPPDATA%\Quipo` 未被截图脚本修改。
- **界面文案**为中文；状态栏时间、示例姓名/课程/备忘内容等来自测试或示例数据，不代表真实用户数据。

## 展示注意

- 截图中的同步目录、本机设备名和 MCP 配置示例（在完整截图中）都是隔离测试实例的演示值，不含真实凭据；README 未选用含 MCP 配置的截图。
- 0.9.0.0 的 Android 备忘页长习惯备注有行高不足导致的截断/重叠，对应页面（`12-memo-habits`、`13-memo-notes`）未用于 README 主图。如需展示这些页面，建议先修复布局再重拍。
- 若以后新增或替换截图，请同步更新本索引、README 中的图片路径与原始图版本号（当前对应 0.9.0.0）。
