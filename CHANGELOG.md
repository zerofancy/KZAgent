# 更新日志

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
