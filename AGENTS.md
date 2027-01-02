# KZAgent 开发约定

## 沟通

- 始终使用中文回复用户和描述计划。
- 先检查仓库中的真实实现，再对代码行为作出判断。

## 项目架构

- 本项目使用 Kotlin 2.5、JVM 21 字节码目标（Release 原生打包内置 JDK 25 与 Compose Desktop AOT 缓存）、Compose Desktop，以及任意 OpenAI-compatible Chat Completions API。内置 DeepSeek、OpenRouter 与小米 MiMo Code 预设，并支持用户添加自定义 `OPENAI_COMPATIBLE` Provider。
- CLI 与桌面端共享 `AgentRuntimeFactory`、`CodingAgent` 和本地工具实现；共同能力应放在共享运行时中，不要复制两套逻辑。
- 新增或修改 `AgentMessage` 类型时，必须同步检查 API 序列化、JSONL 会话读写、上下文压缩、token 估算和桌面消息展示。
- 文件和目录处理必须保持 Windows、macOS 与 Linux 兼容，优先使用 `java.nio.file.Path`，不要硬编码平台路径分隔符。

## 桌面 UI 风格

- 桌面端以 Compose Fluent UI 为主视觉体系。应用外壳、导航、弹出层和常规交互控件应优先使用 `io.github.composefluent` 提供的组件，并从 `FluentTheme` 获取颜色、排版和形状，不要自行硬编码一套近似 Fluent 的样式。
- 新增或修改对话框时统一使用 Fluent `ContentDialog` 或 `FluentDialog`；禁止新增 Material3 `AlertDialog`。标题、正文、按钮和输入框也应优先使用 Fluent `Text`、`Button`、`AccentButton` 和 `TextField`，保持同一弹窗内部的视觉体系一致。
- 页面层级和容器应优先使用 Fluent 的 `Mica`、`Layer`、卡片及语义化背景/描边颜色；图标优先选用 Fluent Icons。强调、危险、禁用、悬停和选中状态必须使用主题提供的语义颜色，确保亮色与暗色主题均清晰可辨。
- Material3 仅保留给 Markdown 渲染器及 Compose Fluent 暂无可用替代的存量复杂控件。确需使用时必须置于 `KZAgentFluentTheme` 的双主题桥接下，并保证颜色、字号、圆角、间距和交互状态与周围 Fluent UI 协调；不得在新界面中引入孤立的 Material 风格区域。
- 修改 UI 前先检查项目中同类 Fluent 组件的现有用法，并对照项目锁定版本的 Compose Fluent API；不要依据其他版本或 WinUI API 猜测参数和行为。

## 桌面 UI 适配

- 桌面界面必须适配窗口缩放和不同内容长度，优先组合使用 `weight`、`fillMaxSize`、`fillMaxWidth` 与 `heightIn`，避免依赖只适合单一窗口尺寸的固定布局。
- 所有可滚动区域都必须提供可见、可拖拽的对应滚动条；滚动内容与滚动条必须共享同一个 `ScrollState` 或 `LazyListState`，并预留空间避免滚动条遮挡内容。
- 保持鼠标滚轮、触控板、滚动条拖拽、键盘焦点和快捷键行为一致；修改输入控件时同时验证 Enter、组合键和多行输入。
- UI 修改应在 Windows、macOS 和 Linux 的 Compose Desktop 行为差异下保持合理退化，并为可提取的交互判断补充单元测试。

## 资源生命周期

- 拥有非 daemon 线程或线程池的资源（如 OkHttpClient 的异步 Dispatcher）必须在应用退出前显式关闭，否则会阻止 JVM 自动退出。
- 新增持有网络客户端、线程池、文件锁、ServerSocket 或 WatchService 等资源的类，必须实现 `AutoCloseable`，并将关闭入口串联到以下位置之一：
  - 桌面端：根 composable 的 `DisposableEffect.onDispose`。
  - CLI 端：`main` 或 `runCli` 中的 `use` 块。
  - 共享运行时：`AgentRuntime`，由 `SessionManager.close()` 与 CLI 的 `use` 统一调用。
- 不要在切换 runtime、删除会话或 invalidate 时仅丢弃引用而不关闭旧资源。
- OkHttp 异步请求应优先使用 `suspendCancellableCoroutine` + `call.cancel()` 以响应取消；关闭客户端时按顺序执行 `dispatcher.cancelAll()` → `dispatcher.executorService.shutdown()` → `connectionPool.evictAll()` → `cache?.close()`。

## 安全与修改

- 对复杂逻辑、非显然的约束和重要设计取舍适当添加注释，说明“为什么这样做”；不要用注释逐行复述显而易见的代码。
- 不得削弱工作区路径边界、敏感路径保护、密钥脱敏或命令审批机制。
- 不得读取、输出或提交 API Key 等密钥。
- 不要提交 `local.properties`、`.kagent/`、`build/`、`.gradle/` 或其他生成产物。
- 修改行为或公开使用方式时，同步更新 README 和相关测试。

## 应用更新与发布维护

- 桌面端更新服务默认地址为 `https://zp.ntutn.top`，软件内部名为 `kzagent`，基于 `kmp-updater` 核心库与 Fluent UI 弹窗实现；包类型按平台严格映射为 Linux `deb`、Windows `exe`、macOS `dmg`。
- 客户端只在「设置 → 应用更新」手动触发检查，不在应用启动时自动联网；`DesktopUpdateState` 保持懒创建底层检查器/下载器并通过根 composable `DisposableEffect.onDispose` 关闭资源。
- 更新检测严格按正整数 `versionCode` 比较，`versionName` 仅用于展示；不得将 `404`（`SOFTWARE_NOT_FOUND` / `NO_MATCHING_PACKAGE`）或其他错误误报为“已是最新版本”，服务端未提供校验摘要时不得宣称已校验。
- 发版升级步骤：
  1. 在 `build.gradle.kts` 中同步更新 `appVersionName` 并严格递增 `appVersionCode`（构建任务 `generateAppVersionMetadata` 会自动同步运行时版本元数据），同步更新 `CHANGELOG.md`、`README.md` 与 `AppUpdateConfigTest`。
  2. 运行完整单元测试与目标平台 Release 打包及验证（例如 Linux：`./gradlew test packageReleaseDeb verifyReleaseTerminal keepKitReport`；Windows：`.\gradlew.bat test packageReleaseExe`；macOS：`./gradlew test packageReleaseDmg verifyReleaseAot verifyReleaseNativeCallbacks`，其中 `verifyReleaseAot` 需 Python 3，并检查最终 DMG 复制安装后缓存是否能强制加载）。
  3. 本机发布凭据保存于 git 忽略的 `local.properties`（`updater.publish.url`、`updater.publish.software`、`updater.publish.token`）或 CI 环境变量 `PUBLISH_TOKEN`。脚本仅在进程内存中读取，严禁读取输出、打印日志或提交 Token 及 R2 预签名 `uploadUrl`（禁止 `set -x`、`curl -v` 等泄露方式）。
  4. 按 `https://zp.ntutn.top/api` 规范执行 R2 直传与原子发布（携带显式非默认 `User-Agent`，例如 `KZAgent-Publisher/<version>`，避免默认脚本 UA 被 Cloudflare 拦截）：
     - 计算安装包精确字节大小与 SHA-256 小写十六进制摘要。
     - 使用独立 `Idempotency-Key` 调用 `POST /api/v1/publish/kzagent/uploads` 登记文件名、大小与 SHA-256 摘要。
     - 向返回的预签名 `uploadUrl` 直接 `PUT` 文件流（严禁携带 `Authorization` 头，且不跟随重定向）。
     - 调用 `POST /api/v1/publish/kzagent/uploads/{uploadId}/complete`（请求体 `{}`），遇 `202` 遵循 `Retry-After` 轮询 `GET .../uploads/{uploadId}` 直至 `status == "READY"`。
     - 使用新的独立 `Idempotency-Key` 调用 `POST /api/v1/publish/kzagent/distributions`（`source = "r2"` 引用 `uploadId`，不重复提交 `downloadUrl` / `packageSize` / `checksum*`），并同时提供 `descriptionMarkdown` 与 `descriptionPlainText`。网络中断或可重试失败时必须沿用原幂等键与原始请求字节重放。
  5. 发布后验证：调用公开只读接口 `GET https://zp.ntutn.top/api/v1/updates?software=kzagent&os=<OS>&arch=<ARCH>&packageType=<TYPE>` 确认返回 `HTTP 200`、版本号、大小与 SHA-256 摘要一致，并对返回的 `downloadUrl` 执行 `HEAD` 校验 `HTTP 200` 与 `Content-Length`。

## 文件规模

- 项目文本文件默认不超过 500 行，包含空行与注释；检查范围为 Git 已跟踪文件及未被忽略的新增文件，跳过二进制文件、符号链接和已删除文件。
- 优先按职责拆分，不通过压缩代码、删除必要说明或修改忽略规则规避限制。
- 个别文件可在 `.codex/file-line-exceptions.json` 按精确相对路径登记 `reason` 和 `max_lines`；豁免仍有上限，禁止目录或通配豁免。存量豁免不意味着允许继续增长。
- 完成修改前运行 `python3 scripts/check_file_lines.py`。Codex 项目级 Stop hook 使用同一检查器；超限时要求继续修复。
- 首次启用或修改 `.codex/hooks.json` 后，在可信项目中通过 Codex CLI 的 `/hooks` 审阅并信任；未信任的 hook 不会执行。已有会话可能需要重新加载配置或重开。
- DSH 侧的项目级入口是 `.dsh/hooks.json`，由已安装的 `@moon16u/dsh-hooks` 插件读取：`Stop` 事件运行同一检查器的 `--dsh-hook` 模式（失败时退出码 2 加 stderr 阻断，成功时 stdout 为空）；`onError: block` 使执行失败也会阻断。
- `.dsh/hooks.json` 的定义与 `~/.dsh/hooks.json`、profile 中的 `commandHooks` 累加生效，每条定义必须在 DSH 的「插件 → 已安装 → 内置插件配置 → 钩子」页面显式批准后才会执行；定义变更后需要重新批准。无需信任记录的子智能体会话请保持 `subagents: false`。

## 验证

- Windows 使用 `.\gradlew.bat test`。
- macOS 和 Linux 使用 `./gradlew test`。
- 提交代码前运行完整测试与 `python3 scripts/check_file_lines.py`；测试应覆盖正常路径、失败路径、会话恢复和上下文压缩等受影响行为。
