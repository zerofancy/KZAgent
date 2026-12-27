# 更新日志

## 1.0.6 — 2026-12-27

### 修复与兼容性

- 修复 Linux Release DEB 安装包桌面图标显示为 Java 默认图标的问题：为基于 `--app-image` 的 Linux `jpackage` 打包任务补充 `--resource-dir` 并提供项目 `KZAgent.png`（1024×1024），避免 JDK 25 `jpackage` 忽略 `--icon` 并用默认 32×32 `JavaApp.png` 覆盖应用图标。

### 验证

- 完整单元测试套件通过：413 项测试，0 失败、0 跳过。
- Linux x86_64 Release 全链路实测通过：`packageReleaseDeb`（核验包内 `/opt/kzagent/lib/KZAgent.png` 与项目 1024×1024 原图逐字节一致，且包含 `/opt/kzagent/lib/kzagent-KZAgent.desktop`、`xdg-desktop-menu` 注册脚本与 JDK 25 AOT 缓存 `app.aot`）、`verifyReleaseTerminal`、`verifyReleaseNativeCallbacks` 及 `keepKitReport`。

## 1.0.5 — 2026-12-27

### 新增与改进

- 支持多模态图片输入与大图预览：桌面端会话输入框与开始新会话页支持通过文件选择、剪贴板粘贴或拖拽附加图片（支持纯图片发送），自动归档至会话专属 `.attachments/` 目录并随会话删除一并清理；消息流使用 Coil 3 渲染图片缩略图，并提供 Fluent 大图预览窗（支持缩放、多图切换、系统打开原图、定位文件夹与复制路径/链接），同时接入 Markdown 图片点击预览。
- 新增异步后台命令执行、统一工具输出截断与会话事件自动唤醒：`run_command` 默认前台等待 15 秒后转入后台并支持 `daemon` 标记，新增 `inspect` 与 `kill` 工具支持按 `tail` / `range` / `search` 检索落盘输出及终止后台进程树；后台命令结束后通过会话事件队列自动唤醒或安全边界注入上下文；桌面端新增后台任务状态徽标与侧栏任务面板。

### 修复与兼容性

- 修复 Linux DEB 安装包未创建桌面启动器入口的问题：为 Linux 打包启用 `shortcut = true`、`menuGroup = "Development"` 与 `appCategory = "devel"`，安装后自动注册带图标的应用菜单项（`.desktop`），卸载时自动清理。

### 验证

- 完整单元测试套件通过：413 项测试，0 失败、0 跳过。
- Linux x86_64 Release 全链路实测通过：`packageReleaseDeb`（内置 JDK 25 AOT 缓存 `app.aot` 及 `/opt/kzagent/lib/kzagent-KZAgent.desktop` 与 `xdg-desktop-menu` 安装脚本）、`verifyReleaseTerminal`、`verifyReleaseNativeCallbacks` 及 `keepKitReport`。

## 1.0.4 — 2026-12-17

### 修复与兼容性

- 修复 macOS Release DMG 制作时改变 JAR 修改时间、导致安装后 JDK 25 AOT 缓存加载失败的问题；新增 `verifyReleaseAot` 验证最终 DMG 在复制安装后的缓存加载与失效检测。
- 桌面启动显式启用 Skiko/JNA 所需的 native access，消除 JDK 25 原生库加载警告。

### 验证

- 完整单元测试套件通过：396 项测试，0 失败、0 跳过。
- macOS Release 全链路实测通过：`packageReleaseDmg`、`verifyReleaseAot`（最终 DMG 复制安装后可强制加载 AOT 缓存，167 个 JAR 与缓存的时间戳保持不变）及 `verifyReleaseNativeCallbacks`。

## 1.0.3 — 2026-12-16

### 新增与改进

- 升级核心依赖至最新稳定版：Kotlin 2.5.0、Compose Multiplatform 1.13.0、Compose Material 3 1.13.0、multiplatform-markdown-renderer 0.46.0、Coil 3.7.0、FileKit 0.17.1、Jsoup 1.24.1、kotlinx-serialization 1.13.0、BossTerm 1.2.185（PTY4J 0.14.0）及 MCP Java SDK 2.2.1。
- Release 原生分发切换为 Gradle Toolchain 管理的 JDK 25 运行时并启用 Compose Desktop `AotMode.AotPrebuild`（支持通过 `-Pcompose.aot.mode` 切换），打包期自动执行隔离、无网络的短暂训练运行以生成并内置 `app.aot` 缓存，加速冷启动。
- 桌面端接入基于 `kmp-updater` 与 Fluent UI 弹窗的应用内更新检查、下载校验与安装引导。
- 为小米 MiMo Provider 接入显式 `web_search` 工具并将默认模型升级至 `mimo-v2.6-pro`。

### 修复与兼容性

- 修复 Windows 11 加载 Segoe Fluent Icons 字体时导航栏展开按钮缺失无障碍 `contentDescription` 的问题。
- 为 BossTerm 1.2.185 的 `ProperTerminalKt` 补回 ProGuard `-keep,includecode` 保护，并为 MCP SDK 2.2.x 新增服务端 Servlet 传输包补充 `-dontwarn`。
- 兼容无 `jmods/` 目录的 JDK 25 发行版（JEP 493）执行 ProGuard，并修复 Windows EXE 打包辅助任务与 JDK 25 AOT 运行时的衔接。
- 编译字节码仍保持 JVM 21 目标，继续兼容现有配置文件、工具协议与 JSONL 会话格式。

### 验证

- 完整单元测试套件全部通过（含新增 `AotTrainingRunTest` 与 `AppUpdateConfigTest`）。
- Windows Release 全链路实测通过：`verifyReleaseTerminal`、`verifyReleaseNativeCallbacks`、JDK 25 AOT 归档生成（`app.aot`）及 `packageReleaseExe`。

## 1.0.2 — 2026-12-04

### 改进

- 桌面端的 `ask_user` 澄清提问改为会话内联 Fluent 卡片，不再弹窗遮挡上下文。
- 支持选择预置选项、自由输入、逐题作答、返回修改及定位待回答问题。
- 取消桌面端五分钟静默超时跳过；空答案需明确选择“跳过此题”。
- 草稿与作答进度随请求保留，切换会话不会丢失；终止任务后禁止提交迟到答案。
- 已提交问答保留为只读摘要；历史恢复时，未完成请求显示为已中断，不自动重放。
- 支持多行输入和 Ctrl/Cmd + Enter 提交，避免输入法组词期间误提交。

### 兼容性

- 命令审批弹窗及审批策略保持不变。
- CLI 提问行为保持不变。
- 继续使用现有工具协议和 JSONL 会话格式。

### 验证

- 完整自动化测试：365 项通过，0 失败、0 跳过。
- 新增作答状态、取消、会话隔离、会话删除、历史恢复、上下文快照及滚动策略测试。
- Linux x86_64 正式 DEB 安装包构建成功；Release 终端字节码与 JNA 生命周期验证通过。
- 本次提供 Linux amd64 安装包；未构建 Windows/macOS 安装包，尚未完成跨平台桌面人工验收。
