# KZAgent — Kotlin AI Coding Agent

当前版本：**1.0.6** · [更新日志](<CHANGELOG.md>) · [正式发布](https://github.com/zerofancy/KZAgent/releases/latest)

**KZAgent** 是一个用 **Kotlin/JVM + Compose Desktop** 构建的轻量级 AI 编程助手。它支持 **DeepSeek** 与 **OpenRouter** 的 OpenAI-compatible Chat Completions API，结合本地文件、命令执行和静态网页获取工具，提供可按会话切换 Provider/模型的桌面聊天界面，并保留 `ask` / `chat` 命令行模式及 `app` 桌面启动命令。

---

## 📋 目录

- [项目概述](#项目概述)
- [快速开始](#快速开始)
- [使用方式](#使用方式)
- [Skills 管理](#skills-管理)
- [MCP 工具](#mcp-工具)
- [项目指令（AGENTS.md）](#项目指令agentsmd)
- [核心架构](#核心架构)
- [工具列表](#工具列表)
- [安全机制](#安全机制)
- [会话持久化](#会话持久化)
- [项目结构](#项目结构)
- [配置参考](#配置参考)
- [技术栈](#技术栈)

---

## 项目概述

KZAgent 的核心思想是让大语言模型（LLM）通过工具调用（Tool Calling）与本地开发环境交互：

1. **用户提问** → 桌面端或 CLI 将问题发送给当前会话选择的模型
2. **模型推理** → 模型决定直接回答或调用工具
3. **工具执行** → Agent 在本地执行模型选择的工具（读文件、搜索、编辑等）
4. **结果反馈** → 工具执行结果返回给模型，继续推理
5. **输出答案** → 模型给出最终回答

工具调用采用**积分配额（Tool Quota）**控制：每个工具消耗不同积分（本地只读操作 1 分、`apply_patch` 2 分、`run_command` / `fetch_web_page` 5 分、`ask_user` 每题 1 分），初始配额 100 分，偏低时模型会收到警告并自动扩容 50 分；配额只是软性成本提示。与 DSH 的策略一致，Agent 循环不设单轮请求数、工具调用数或累计 token 硬上限，失控任务由上下文自动压缩与用户主动终止来控制，只读工具的并发另受 `maxParallelToolCalls` 限制。

---

## 快速开始

### 1. 配置 API Key

**方式一（推荐）：通过桌面应用内置设置面板配置。** 首次启动桌面应用时如未检测到任何 Provider API Key，将自动打开设置面板；你也可以随时通过侧边栏的「⚙ 设置」按钮进入。你可以添加一个或多个任意类型的 OpenAI 兼容 Provider（内置 DeepSeek / OpenRouter 模板，也支持自定义端点），并选择其中一个作为默认。保存后可在对话顶部从在线目录搜索和切换模型。

**方式二：手动创建配置文件 `kzagent/config.json`：**

- Windows: `%APPDATA%\kzagent\config.json`
- macOS: `~/Library/Application Support/kzagent/config.json`
- Linux: `$XDG_CONFIG_HOME/kzagent/config.json`，未设置时使用 `~/.config/kzagent/config.json`

```json
{
  "providers": [
    {
      "id": "deepseek",
      "name": "DeepSeek",
      "kind": "DEEPSEEK",
      "apiKey": "sk-xxxxxxxxxxxxxxxx",
      "baseUrl": "https://api.deepseek.com"
    },
    {
      "id": "custom",
      "name": "My Provider",
      "kind": "OPENAI_COMPATIBLE",
      "apiKey": "sk-xxxxxxxxxxxxxxxx",
      "baseUrl": "https://api.example.com/v1"
    }
  ],
  "defaultModel": {
    "provider": "deepseek",
    "modelId": "deepseek-v4-pro"
  }
}
```

`kind` 支持 `DEEPSEEK`、`OPENROUTER`、`MIMOCODE`（小米 MiMo Code，默认端点 `https://api.xiaomimimo.com/v1`）以及 `OPENAI_COMPATIBLE`（任意 OpenAI 兼容端点，通过 `GET {baseUrl}/models` 获取模型列表）。`id` 是每个 Provider 的唯一标识，用于持久化会话的模型选择。

> **MiMo 服务端联网搜索说明：** 当且仅当使用 `MIMOCODE` Provider 时，KZAgent 会向 Agent 自动注册显式 `web_search` 工具，由模型按需主动调用；调用时通过隔离的单轮 MiMo 服务端检索请求（`force_search: true`，`max_keyword: 3`，默认 `limit: 3`）返回摘要、引用来源与搜索用量，避免普通编码与工具循环轮次隐式重复联网。使用前请先在 [MiMo 控制台插件管理页](https://mimo.mi.com/platform/console/plugin) 开通 Web Search 插件（该插件按调用次数独立计费，未开通时工具会返回明确提示）。其他 Provider 暂不注册该工具。

也可以通过环境变量提供，且当 JSON 中未配置对应 Provider 时生效：

```bash
export DEEPSEEK_API_KEY=sk-xxxxxxxxxxxxxxxx
export OPENROUTER_API_KEY=sk-or-xxxxxxxxxxxxxxxx
export MIMOCODE_API_KEY=sk-mimo-xxxxxxxxxxxxxxxx
```

### 可选配置项

`config.json` 顶层还支持以下可选字段：

| 字段 | 默认值 | 说明 |
|------|:------:|------|
| `sensitivePathProtection` | `false` | 敏感路径保护开关。开启后拦截对 `local.properties`、`.env` 等本地敏感配置文件的访问 |
| `contextWindowSize` | `1000000` | 模型目录未返回上下文长度时的回退值 |
| `approvalMode` | `AUTO` | 审批模式：`AUTO`、`MANUAL` 或 `FULL` |
| `userPrompt` | `""` | 附加在系统提示词之后的自定义规则 |
| `maxParallelToolCalls` | `10` | 每批并发执行的只读工具调用上限（对应 DSH 同名配置）；`1` 表示串行，修改后需新建或重建会话运行时生效 |

> **旧版 `config.properties` 自动迁移：** 首次启动时若只存在旧的 `config.properties`（`deepseek.*` / `openrouter.*` key）而没有 `config.json`，KZAgent 会自动读取并迁移为 `config.json`，无需手动转换。

### 2. 运行

CLI 首次运行 `chat`（含无参数运行）或 `ask` 时，若缺少 Provider 配置，会进入交互设置：选择 DeepSeek、OpenRouter、MiMo Code 或自定义 Provider，填写 API Base URL、模型 ID 和 API Key。支持直接回车采用提示的默认值；全部填写完成后保存到同一份 `config.json`，并继续原来的命令。输入 `/cancel` 或结束输入可取消，不写入配置。已有配置会直接使用，损坏的配置文件会报错而不会被设置流程覆盖。

直接在终端运行且支持控制台时，API Key 输入不回显；通过 Gradle 等没有 Console 的环境运行时会提示可能回显。脚本或 CI 建议预先通过环境变量或配置文件提供凭据，避免交互提示。

项目使用 Gradle 和 JVM 21。开发时请安装 JDK 21，并在需要时设置 `JAVA_HOME`。

桌面 UI 使用 [zerofancy/compose-fluent-ui fork](https://github.com/zerofancy/compose-fluent-ui)，通过 JitPack 固定依赖 `0.2.0-dev-20261114.1`（模块组名 `com.github.zerofancy.compose-fluent-ui`）。主项目和 BossTerm PoC 均使用该版本，源码包名仍为 `io.github.composefluent`。

```bash
# 交互式多轮对话（等同于 chat）
./gradlew run

# 启动桌面应用，预选当前工作区并进入开始新会话界面
./gradlew run --args="app"

# 单次提问
./gradlew run --args="ask \"列出当前项目文件\""

# 显式启动交互式多轮对话
./gradlew run --args="chat"

# 携带初始问题的交互式对话
./gradlew run --args="chat \"分析一下项目架构\""
```

### 3. 打包桌面应用

Release 通过 JitPack 加载 [ComposeDesktopKeepKit](https://github.com/zerofancy/ComposeDesktopKeepKit) `v0.2.6`。插件按最终解析的依赖版本生成规则，覆盖 MCP SDK 及其传递依赖、JNA 的原生调用和回调生命周期。应用侧在 `compose-fluent.pro` 保留 Fluent / Haze 兼容性警告抑制、MCP SDK 2.2.x 新增服务端 Servlet 传输包的 `-dontwarn`，以及 BossTerm `ProperTerminalKt` 的 `-keep,includecode` 方法体保护。

Release 原生分发默认使用 Gradle Toolchain 自动解析的 **JDK 25** 运行时，并在 Compose Multiplatform 1.13.0 下启用 **`AotMode.AotPrebuild`**（构建期自动执行隔离、无网络的短暂训练运行，生成并打包 `app.aot` 缓存以加速首次及后续冷启动）。在无图形界面的环境中构建时，Linux 可通过 `xvfb-run` 提供虚拟显示，或使用 `-Pcompose.aot.mode=appcds|appcds-auto|none` 切换/关闭 AOT 模式（并支持 `-Pcompose.aot.logging=true` 开启运行时 AOT 日志）。

macOS 的 `packageReleaseDmg` 使用 `ditto` 保留训练后 `.app` 的文件元数据，再通过 `hdiutil` 生成带有 Applications 安装快捷入口的 DMG，避免 jpackage 制作安装器时改变 JAR 修改时间导致 AOT 缓存失效。安装时从 DMG 拖入 Applications 即可；自行复制应用时也应保留文件修改时间。运行 `./gradlew verifyReleaseAot`（需 Python 3）会从最终 DMG 复制应用到临时安装目录，核对 JAR/缓存内容及时间戳，再以 `-XX:AOTMode=on` 强制验证缓存可加载，并验证时间戳变化会被拒绝。桌面启动参数同时启用 `--enable-native-access=ALL-UNNAMED`，供 Skiko/JNA 加载原生库。

在 Linux 或 macOS 上运行以下命令。Windows 将 `./gradlew` 换成 `.\gradlew.bat`。

```sh
./gradlew test
./gradlew verifyReleaseTerminal verifyReleaseNativeCallbacks keepKitReport
```

`verifyReleaseTerminal` 检查优化后的终端渲染类字节码。`verifyReleaseNativeCallbacks` 检查 JNA 在垃圾回收后仍保持加载，并在 macOS 的图形环境中反复执行目录选择器使用的 AppKit 主线程回调。`keepKitReport` 输出依赖匹配报告及生成规则的位置。

发布到应用内更新服务时，先把发布凭据写入已被 git 忽略的 `local.properties`（`updater.publish.url`、`updater.publish.software`、`updater.publish.token`；CI 环境可改用环境变量 `PUBLISH_TOKEN`），再运行 `python3 packaging/publish.py <安装包路径>`。脚本从构建产物读取版本号，按本机平台确定系统、架构与包类型，以 CHANGELOG 中对应版本的条目作为更新说明，依次完成上传登记、R2 直传、校验和发布分发，并通过公开更新接口与下载地址回读确认。Token 与预签名上传地址只在进程内存中使用，不会输出到日志。

Windows 安装包使用固定的升级 UUID，并允许新构建的相同版本覆盖已安装版本：

```powershell
.\gradlew.bat packageReleaseExe
```

产物位于 `build/compose/binaries/main-release/exe/`。`packageReleaseExe` 生成的是安装器；安装后的应用程序位于安装目录中的 `KZAgent.exe`。发布新版本时应同步提升 `build.gradle.kts` 中的 `appVersionName` 与递增的数值 `appVersionCode`（用于应用内更新比对），相同版本覆盖仅用于修复构建或重复安装。

---

## 使用方式

### 桌面应用

使用 `app` 参数从命令行启动桌面窗口：

```bash
./gradlew run --args="app"
```

桌面应用启动后显示“开始新会话”页面，加载历史会话但不自动创建空会话。会话按**项目**分组：项目具有可自定义的名称和固定的工作区目录，同一目录可以创建多个项目。命令行启动 GUI 时，启动目录只对应一个项目则预选该项目；对应多个项目时要求明确选择；没有对应项目时引导新建，确认前不保存项目。桌面 GUI 在同一用户下只运行一个实例；已有窗口时再次执行 `kza app`，原窗口恢复到前台并进入开始页，按相同规则解析转发目录，保留未发送的任务文本、模型和审批选择。通过桌面图标或 Dock 重复启动只恢复原窗口。

桌面端支持：

- 使用 Compose Fluent + Material 3 双主题桥接的 Fluent UI 桌面界面；弹出确认、会话重命名/删除、Todo 和人工审批统一使用 Fluent ContentDialog，完整 NavigationView 会在宽屏显示固定左栏、窄屏切换为紧凑浮层，并支持亮/暗主题
- 左侧固定提供“创建新会话”和“新建项目”入口，下方项目列表与会话条目滚动。项目行可展开/收起、新建会话、重命名以及删除空项目；名称不会被固定为目录名，空项目重启后仍保留。不能删除非空项目，删除项目不会删除工作区文件；首版不支持修改项目路径或移动会话。
- 开始页选择项目、模型、审批方式并输入任务，首次有效发送才创建会话。明确创建项目会立即保存项目，但不会创建空会话或 runtime。草稿在本次应用运行期间保留，关闭应用后不保存。审批方式仍是全局设置，提交后对所有会话生效；其他任务运行时不能通过开始页更改全局审批方式。创建失败保留草稿，创建后的模型请求失败留在已创建会话，可在该会话重试。
- **同路径项目共享磁盘文件，并非 worktree 或文件沙箱**；项目内与跨项目的会话都保持独立上下文、Todo、runtime 和终端。项目名称仅用于组织和展示，不自动注入模型提示词。
- 加载平台应用数据目录中的历史会话用于续聊；旧的按路径分组会话自动归入各路径的默认项目，保留历史文件位置和全部消息。迁移可中断重试，已指定的项目归属不会因同路径新建项目而改变；异常会话会显示加载诊断，不静默丢弃。
- 会话列表、消息历史、设置和审批详情等滚动区域均提供可拖拽的桌面滚动条；切换会话时消息历史自动定位到底部，聊天区还提供顶部/底部快捷跳转按钮
- Markdown 超宽表格提供独立、可拖拽的横向滚动条，单元格内容会换行完整展示
- 折叠侧栏时，会话显示 2～3 字短标签（默认“新会话 N”显示为“会N”），当前会话保留 Fluent 选中指示条，运行中的会话显示独立圆点；悬停或键盘聚焦可查看完整名称、项目路径和运行状态。
- NavigationView 底部提供**设置面板**入口；展开侧栏时，重命名和删除按钮默认隐藏，鼠标悬停到某个会话行才会在其右侧显示
- 设置面板可将 `kza` 安装为当前用户的全局命令；应用只维护用户级命令目录和 PATH，不修改系统级 PATH
- 设置面板提供**应用更新**区（默认对接 `https://zp.ntutn.top`，软件内部名 `kzagent`），仅在手动点击「检查更新」时请求更新服务，不在启动时自动联网。发现新版本后通过 Fluent 更新弹窗展示版本对比、更新说明与校验状态，支持应用内流式下载与 SHA-256 / SHA-512 校验、取消清理以及系统浏览器下载回退；Linux DEB 支持直接调用系统提权安装（不支持时自动回退保存至用户下载目录），Windows EXE 与 macOS DMG 支持打开安装包或所在目录。本地联调可通过 `-Dkzagent.updater.baseUrl=...`、`-Dkzagent.updater.software=...` 与 `-Dkzagent.updater.allowInsecureHttp=true` 覆盖默认服务地址。
- 主聊天页右侧提供默认折叠的**会话侧边栏**，收纳审批模式下拉菜单、上下文进度与 Todo 面板，并由顶部图标按钮切换显隐
- 会话顶部提供紧凑的 Fluent 图标按钮，用于展开/收起右侧工具栏和底部终端；实心图标表示已展开，线框表示已收起，悬停显示操作提示。点击终端图标或按「Ctrl + 反引号」打开 BossTerm 底部终端；首次展开从当前会话工作区启动 Shell。每个会话拥有独立的终端标签，点击「＋」创建新 Shell，可分别运行服务、测试等任务；新标签总是从会话工作区启动，不继承其他标签的当前目录。标签优先按可用宽度收缩，放不下时提供可拖拽的横向滚动条；切换和缩放窗口时保持选中标签完整可见，新建、重启和折叠按钮固定在右侧。拖拽分隔线调整高度；窗口高度不足时暂时隐藏面板，进程继续运行。
- 标签栏直接从标签开始，右侧提供新建、重启当前终端和折叠按钮，支持连续创建、关闭和切换标签。折叠保留全部标签和进程；标签上的「×」结束对应终端，启动中或运行中关闭 / 重启需要确认。Shell 自然退出后保留输出和退出码，可显式重启。关闭最后一个标签后保留空面板，可点击「新建终端」重新创建；再次展开不会自动启动 Shell。清理失败保留标签及资源归属，并提供「重试清理」。
- 应用不设置活跃终端或保留标签的数量上限，不会自动淘汰已有终端。切换标签、会话或修改模型保留进程与输出，后台终端继续运行。删除会话会关闭其关联的全部终端标签并清理进程，其他会话的终端不受影响；清理失败时保留会话并提示重试。完全退出应用会清理全部终端及捕获到的子进程。macOS 仅关闭窗口仍保持驻留，`Command + Q` 才完全退出。终端标签、状态和输出不跨应用启动恢复，不自动重放命令。
- 本地终端按当前用户权限执行，初始目录不构成沙箱；Agent 的 `run_command` 仍使用原审批和执行链路，Agent 不控制此终端，终端输出不自动写入聊天历史或发给模型。终端不启用 BossTerm 的安装向导、MCP、分享、daemon、OSC 52 或文件传输；独立设置存于应用数据目录的 `terminal/`。
- 桌面端发生未捕获异常（包括 Compose 渲染、事件和后台线程异常）时，会在独立窗口中显示脱敏错误详情，可选择「复制错误信息」「关闭应用」或「关闭提示」。同一时间只显示一个错误窗口；主界面的渲染异常不保证可恢复，建议复制信息后关闭应用并重新启动。若报错窗口的 Compose 渲染也不可用，则使用原生文本界面兜底。正常协程取消不弹窗，完整脱敏堆栈仍记录在 `desktop.log`。
- 启动时自动检测配置：如未设置 API Key 或配置加载失败，将**默认跳转到设置界面**，保存有效配置后再加载会话
- 配置、历史会话和本地文件工具均在后台 IO 调度器中读写，加载或搜索大型工作区时不会阻塞桌面 UI
- 在状态栏显示模型请求、工具执行和审批状态；助手回复在模型流式生成时逐段显示，失败重试会先丢弃上一条未完成的部分文本
- 复杂任务可由模型维护与会话绑定的多层 Todo；侧边栏内常驻只读进度面板，并实时反映工具更新
- 支持自动、手动和全部放行三种审批模式；高风险人工审批使用单独的警告弹窗
- 输入框使用 `Enter` 发送；macOS 使用 `Command + Enter` 换行，Windows 和 Linux 使用 `Ctrl + Enter` 换行
- 支持多模态图片输入与 Coil 3 渲染：在会话输入框与开始新会话页均可通过「添加图片」按钮、剪贴板粘贴（截图或图片文件）或拖拽图片文件（支持 PNG / JPG / WebP / GIF，单张最大 20 MiB，单条消息最多 10 张）附加图片发送给支持视觉的模型；图片自动归档至会话专属 `.attachments/` 目录并随会话删除一并清理。用户消息中的图片缩略图与 Markdown 图片均支持点击打开 Fluent 大图预览窗（支持缩放、多图切换、系统打开原图、定位所在文件夹及复制路径/链接）。
- macOS 上关闭主窗口后应用会继续驻留；再次点击 Dock 图标可恢复原窗口和会话，使用 `Command + Q` 可完全退出
- macOS 打包应用保留系统加载的原生 Dock 图标，保持启动前后的显示尺寸一致；开发运行及其他平台使用原始高清图片，避免放大小尺寸窗口图标后出现模糊
- 点击终止会取消正在进行的 Retrofit 模型请求；若正在执行命令，还会终止对应进程树

### `kza` — 用户级全局命令

在已安装桌面应用的设置页点击「安装 kza 命令」。macOS 和 Linux 默认安装到 `~/.local/bin/kza`，Windows 默认安装到 `%LOCALAPPDATA%\KZAgent\bin\kza.cmd`；如果目录尚未加入 PATH，应用会为当前 shell 或 Windows 用户 PATH 添加配置，新打开的终端生效。

Windows 上的 CLI 子命令使用安装包内的控制台 Java 启动器，以保持 PowerShell/CMD 的标准输入输出；`kza app` 仍使用桌面启动器异步发起请求。如果 GUI 已经运行，该请求只会把当前目录转发给现有实例，不会保留第二个桌面进程。

```bash
kza                         # 等同于 kza chat
kza ask "分析当前项目"       # 单次提问
kza chat                    # 交互式对话并恢复最近会话
kza app                     # 在当前目录打开开始新会话界面并启动 GUI
```

应用可以幂等更新自己安装的命令。若 PATH 中已经存在其他来源的 `kza`，为避免覆盖用户文件，安装会停止并显示冲突路径。

### `ask` — 单次提问模式

执行一次提问，模型经过多轮工具调用后只输出最终答案，然后退出。

```bash
./gradlew run --args="ask \"搜索所有包含 TODO 的文件\""
```

### `chat` — 交互式对话模式

无参数启动等同于 `chat`。进入持续对话界面后可以连续追问，并支持以下功能：

- **断点续聊**：启动时自动加载最近一次会话历史
- **多轮追问**：每次回答后可输入新的问题
- **退出**：输入空行或 `exit` / `quit` 结束对话

```
$ ./gradlew run --args="chat"
You: 介绍一下这个项目
Assistant:
...
You (empty to exit): 帮我优化一下代码
Assistant:
...
You (empty to exit):
Chat ended.
```

---

## 项目指令（AGENTS.md）

KZAgent 支持使用工作区中的 `AGENTS.md` 为 Agent 提供持久的项目约定：

- 每个 session 创建时读取工作区根目录的 `AGENTS.md`，并将完整内容固化到基础系统提示词中。根指令不会受上下文压缩影响，session 中途修改后需新建或重建 session 才会生效。
- 当 `read_file` 成功读取工作区子目录中的文件时，从工作区根目录下一层到目标文件父目录逐层发现 `AGENTS.md`，按浅到深顺序加载；越接近目标文件的规则优先级越高。经审批读取的工作区外文件不会触发外部 `AGENTS.md` 加载。
- 空的 `AGENTS.md` 会被忽略。KZAgent 不限制单个指令文件大小，也不会截断或自动压缩文件内容。
- 同一份非空子目录指令在两次上下文压缩之间只加载一次。压缩成功后会开启新的加载周期，再次读取相应目录时允许重新加载，即使旧指令仍在最近消息窗口中。
- 子目录指令会记录到 session JSONL，并作为系统消息发送给模型，但不会显示在桌面对话列表中。落入压缩摘要区的子目录指令会被丢弃。
- 当前仅识别规范文件名 `AGENTS.md`，不读取全局指令、`AGENTS.override.md` 或其他备用文件名。

示例：

```text
workspace/
├── AGENTS.md              # 整个 session 始终生效
└── src/
    ├── AGENTS.md          # 读取 src/ 下文件后加载
    └── feature/
        ├── AGENTS.md      # 读取此目录文件后在 src/ 规则之后加载
        └── Feature.kt
```

---

## 核心架构

### 工作流程

```
用户输入
    │
    ▼
┌──────────────────┐
│  CodingAgent      │  ◄── 核心循环（积分配额制，自动扩容）
│  运行推理 → 检查   │
│  工具调用 → 执行   │
│  结果 → 继续推理   │
└──────────────────┘
    │
    ├── OpenAiCompatibleClient ──► DeepSeek / OpenRouter
    │
    └── LocalTools
         ├── list_files     (只读，无需审批)
         ├── read_file      (工作区内只读；外部或敏感文件按策略审批)
         ├── search_text    (只读，无需审批)
         ├── apply_patch    (Git 补丁编辑，无需审批)
         ├── run_command    (按自动 / 手动 / 全部放行策略审批)
         ├── fetch_web_page (公开静态网页获取，无需审批)
         ├── ask_user       (向用户发起澄清提问，每题 1 积分)
         ├── todo_read      (查看会话 Todo，零积分)
         └── todo_write     (原子更新会话 Todo，零积分)
```

### 主要组件

| 组件 | 文件 | 职责 |
|------|------|------|
| **CodingAgent** | `agent/CodingAgent.kt` | Agent 核心循环：调度模型推理与工具执行 |
| **AgentsInstructionsLoader** | `agent/AgentsInstructionsLoader.kt` | 加载根目录与子目录 `AGENTS.md` 项目指令 |
| **PromptBuilder** | `agent/PromptBuilder.kt` | 构建系统提示词（定义 Agent 行为规则） |
| **OpenAiCompatibleClient** | `llm/DeepSeekClient.kt` | 通过 OkHttp 调用不同 Provider 的流式 Chat Completions API，支持工具调用、错误解析与协程取消 |
| **ModelCatalogService** | `llm/ModelCatalogService.kt` | 在线加载并规范化 DeepSeek/OpenRouter 模型目录与能力元数据 |
| **SessionWriter** | `agent/SessionWriter.kt` | 以 JSONL 格式将消息流写入会话文件 |
| **SessionReader** | `agent/SessionReader.kt` | 从会话文件读取历史消息，恢复对话上下文 |
| **DesktopSessionHost** | `desktop/app/DesktopSessionHost.kt` | 桌面入口与模块组装；页面状态、副作用、页面内容、会话执行、导航与弹窗绑定分别位于 `DesktopSessionUiState`、`DesktopSessionEffects`、`DesktopSessionPane`、`DesktopConversation` 和 `DesktopSessionBindings` |
| **SessionManager** | `desktop/session/SessionManager.kt` | 桌面端多会话管理：新建、切换、重命名、删除 |
| **AppConfigLoader** | `config/AppConfig.kt` | 从用户配置文件 / 环境变量加载配置 |
| **LocalTools** | `tools/LocalTools.kt` | 本地及网页工具的统一注册 |
| **WebPageService** | `tools/WebPageService.kt` | 公网静态页面请求、SSRF 防护、解析与正文提取子代理 |
| **TodoStore / TodoTools** | `todo/TodoStore.kt` / `tools/TodoTools.kt` | 会话 Todo 的分层状态、原子持久化、提醒计数和模型工具 |
| **PathGuard** | `tools/PathGuard.kt` | 路径解析与工作区边界判断 |
| **ApprovalPolicy** | `tools/Approval.kt` | 通用审批策略、风险分析与专用审批 Agent |

---

## 工具列表

Agent 可以通过以下工具与工作区和公开网页交互：

| 工具名称 | 需要审批 | 功能描述 |
|-----------|:--------:|----------|
| `list_files` | ❌ | 列出工作区目录结构（深度 1–8，最多 500 项） |
| `read_file` | 条件 | 工作区内直接读取；外部或受保护文件按审批模式处理 |
| `search_text` | ❌ | 在文本文件中大小写不敏感搜索子串（最多 200 个结果） |
| `apply_patch` | ❌ | 用单个 Git unified diff 更新、创建或删除多个文件 |
| `run_command` | ✅ | 按全局审批模式执行 shell 命令；默认前台等待 15 秒，超时自动转入后台并返回 `task_id`，完成后自动唤醒会话回灌结果 |
| `inspect` | ❌ | 只读检索后台/已完成命令（`task_id`）或超限工具落盘输出（`output_id`），支持 `tail`、`range`、`search` 模式，消耗 1 积分 |
| `kill` | ❌ | 终止当前会话中由 `run_command` 启动的指定后台命令进程树（`task_id`），消耗 1 积分 |
| `fetch_web_page` | ❌ | 获取公开静态 HTTP(S) 页面，返回请求元数据、Markdown 正文和最多 20 个关键链接 |
| `ask_user` | ❌ | 向用户顺序提出澄清问题；每题最多 3 个预置选项，可自由输入或跳过，每题消耗 1 积分 |
| `todo_read` | ❌ | 读取当前 session 的完整分层 Todo 和叶子任务进度，消耗 0 积分 |
| `todo_write` | ❌ | 以原子批次创建、修改、完成/重开或删除 Todo，消耗 0 积分 |

### 工具设计原则

- **只读工具**中 `list_files` / `search_text` 严格限制在工作区；`read_file` 可在审批后读取单个工作区外文件。`list_files`、`read_file`、`search_text`、`inspect`、`fetch_web_page`、`todo_read` 等标记为并行安全的连续调用会在同一批内以 `maxParallelToolCalls`（默认 10，1 为串行）为并发上限的有界池中执行，结果仍按模型请求顺序回填并保持配对；系统提示词同时引导模型把多个相互独立的只读调用放在同一次回答中，写入与命令调用仍保持先后顺序
- **文件编辑工具**（`apply_patch`）不要求审批，使用单个 `patch` 参数传递标准 Git unified diff
  - 可在一次调用中更新、创建或删除多个文件
  - 自动识别 UTF-8（含 BOM）、UTF-16、UTF-32、GB18030/GBK 和 Windows-1252
  - 编辑已有文件时保留原编码、BOM 与换行符风格
- **命令执行与后台任务**（`run_command` / `inspect` / `kill`）统一经过当前审批模式；风险分析用于决定自动判断或人工确认，不再直接剥夺用户授权执行的能力
  - 默认前台等待 `wait_seconds = 15`（可设为 `0` 立即后台启动，或设 `daemon = true` 标记常驻进程）；超时后不强杀进程，而是返回 `pending` 与 `task_id`
  - 命令实时输出持续落盘到会话专属输出目录（单文件上限 16 MiB 防写满磁盘），按原始字节解码（UTF-8 严格解码 + 平台默认 charset / GB18030 / GBK 回退）；后台命令结束后通过会话级事件队列（`SessionEventQueue`）在空闲时自动唤醒模型或在繁忙时的安全边界注入上下文
  - 任意工具（含 `run_command`、MCP、`read_file`、`search_text`、`fetch_web_page` 等）的超大返回均由 `CodingAgent` 的 `ToolOutputGuard` 统一执行 Head+Tail 截断并落盘，模型可通过 `inspect` 按 `tail` / `range` / `search` 按需检索任意片段
- **网页获取**（`fetch_web_page`）仅接受单个公开 HTTP(S) URL。HTML 会先清理脚本、样式、表单和页面框架，再由一次无工具、无历史的专用子代理提取正文；完整 HTML 不会返回主 Agent
- **Todo 工具**不访问工作区，也不需要审批。`todo_write` 的 `operations` 按顺序执行并整体提交，支持 `create`、`update`、`set_status`、`delete`；任一操作失败时不会保存整批修改
- **用户提问**（`ask_user`）在桌面端以会话内的 Fluent 卡片逐题展示，不遮挡上下文，也不会超时自动跳过。可选择预置选项或自由输入，支持返回上一题修改，最后统一提交；空答案不能提交，需明确点击“跳过此题”。Enter 换行，Ctrl/Cmd + Enter 提交当前题（输入法组词期间不提交）。等待期间可滚动查阅上下文、点击“定位问题”返回，或终止任务；切换会话会保留本次请求的草稿与进度。提交后保留只读问答摘要，终止或重启后未完成的请求显示为已中断，不自动恢复执行。命令审批弹窗不受影响。在 CLI 仍逐题提示输入，保留提示中明确标注的 5 分钟超时与空输入跳过行为。
  - Todo 使用唯一 `id` 和可选 `parent_id` 组成多层结构；完成/重开父项会级联整棵子树，父项状态也会根据直接子项自动汇总
  - 持久化状态只有 `pending` 和 `completed`；工具输入中的 `in_progress` 会兼容归一化为 `pending`
  - 模型应在每个阶段完成后及时更新对应项目，不使用重复的 `pending` 表示“开始执行”；无实际变化的批次返回 `changed:false` 且不增加 revision
  - 模型在跨多个步骤、文件或工具轮次的复杂任务中会优先建立 Todo；简单单步任务无需创建
  - 存在未完成项且连续 7 次模型回复未调用 Todo 工具时，下一次请求会加入 reminder；后续只有距离上次 reminder 已超过 3 次模型回复时才会再次提醒。任一 Todo 工具调用或全部完成都会重置计数
  - 主 Agent 输出不再调用工具的最终回复时，如果 Todo 非空且所有项目均已完成，运行时会自动清空列表；未完成项目会保留到后续对话

### 当前网页能力限制

`fetch_web_page` 只处理服务器直接返回的 HTML、纯文本、JSON、XML、RSS 和 Atom 内容。它不会执行 JavaScript，也不支持点击、滚动、Cookie、登录态、验证码、自定义请求头、二进制下载或内网页面。遇到 SPA 空壳或要求启用 JavaScript 的页面时，结果会包含能力限制警告。

---

## 安全机制

### 🔒 路径安全（PathGuard）

所有写操作、目录枚举和批量搜索路径都会被**归一化**和**校验**，确保不会逃逸出工作区根目录。`read_file` 是唯一例外：绝对路径、`../` 或符号链接指向的工作区外普通文件会进入统一审批流程；批准后只读取本次指定的行范围。

### 🚫 敏感路径保护

启用敏感路径保护后，以下文件会从直接读取改为按审批模式处理：

- `.env`、`local.properties`（历史本地敏感配置文件）
- 密钥文件、密码文件等

### 🛡️ 命令安全校验

`run_command` 通过轻量 Shell 词法切分器解析复合命令（支持 `&&`、`||`、`;`、`|`、多行脚本、引号与无害重定向如 `2>&1`、`>/dev/null`），按子命令维度执行护栏分析而非对组合语法一刀切拦截：

1. **自动审批（默认，工作区护栏模式）**：工作区内的常规命令、管道过滤、构建/测试、脚本与临时文件清理直接毫秒级本地放行，不再阻断模型编排命令或调用慢速审批模型；仅在命中高危护栏（系统提权/破坏命令、工作区外或根目录/ `.git` 删除、越界输出重定向、远端脚本管道执行 `curl | bash`、不可逆或远端 Git 操作如 `git push` / `git reset --hard` / `git clean -f` / `git branch -D`、系统凭据路径或受保护敏感文件）时转人工确认。工作区外文件读取与 MCP 工具由人工确认，非敏感/非高危项支持按当前会话记住授权。
2. **手动审批**：所有命令、外部读取与 MCP 工具由用户确认，非高危且非敏感项支持「本会话记住」避免重复打扰。
3. **全部放行**：视为持续授权，不再进行护栏拦截或弹出人工确认，并以当前应用用户权限执行。
4. **命令执行等待**：命令默认前台等待 15 秒（可配置 0–300 秒），超时转入后台持续运行；这不是审批等待超时。

### 🌐 网页请求安全

`fetch_web_page` 在建立连接时检查 DNS 解析结果，拒绝 localhost、环回、私网、链路本地、组播和保留地址；每次重定向都会重新校验。请求最多跟随 5 次重定向、总耗时最多 30 秒，解压后的响应体最多 2 MiB，并拒绝二进制内容。网页内容始终视为不可信数据，正文提取子代理不能调用任何工具。

桌面端高风险审批必须点击“仍然执行”，Enter 不会批准；CLI 必须输入完整的 `yes`。

### 🔑 API Key 脱敏

所有错误消息中的 API Key 都会被自动替换为 `***REDACTED***`，防止密钥在日志或终端中泄露。

---

## 会话持久化

每次交互通过 **SessionWriter** 自动以 **JSONL 格式**（每行一条 JSON）写入平台应用数据目录。桌面端通过项目 ID 组织会话，不再以路径或磁盘子目录决定分组；CLI 仍按工作区 hash 子目录保存历史。加载时兼容两种位置，不移动既有文件：

```
{AppDataDir}/
├── projects.json                        # 项目注册表及旧/CLI会话的默认归属映射
├── session-project-collapses.json        # 按项目 ID 保存展开状态
├── session-group-collapses.json          # 旧路径分组状态，仅作兼容迁移
└── sessions/
    ├── session-{uuid}.jsonl              # 桌面新会话
    ├── session-{uuid}.jsonl.name         # 会话名
    ├── session-{uuid}.jsonl.workspace    # 不可变的工作区路径快照
    ├── session-{uuid}.jsonl.project      # 所属项目 ID
    ├── session-{uuid}.jsonl.model        # Provider / 模型选择
    ├── session-{uuid}.jsonl.todos.json   # Todo、revision 和提醒状态
    └── {workspace}-{sha256hash}/         # CLI 或旧会话，辅助元数据紧邻对应 JSONL
        └── session-*.jsonl
```

项目注册表或引用损坏时保留原数据并提示修复后重试，未知 schema 不会被当前程序自动覆盖。目录失效不删除项目和历史，但无法创建会话或执行工具。CLI `ask/chat` 不新增项目参数；桌面加载其无项目归属的历史时，归入该路径固定的默认项目，不猜测最近使用的同路径项目。

**每条记录格式：**

| 字段 | 说明 |
|------|------|
| `time` | ISO-8601 时间戳，记录消息写入时间 |
| `role` | 消息角色：`system`、`user`、`assistant`、`tool`、`summary`、`context_snapshot` 等 |
| `content` | 消息正文 |
| `tool_calls` | （仅 assistant）模型请求的工具调用列表，含 `id`、`name`、`arguments` |
| `tool_call_id` / `name` / `is_error` | （仅 tool）工具执行结果对应的调用 ID、工具名和错误标记 |
| `context_tokens` | （仅 assistant / context_snapshot）写入时的累计上下文 token 数 |

**启动恢复行为：**

| 模式 | 行为 |
|------|------|
| 桌面图标启动 | 自动加载所有历史会话，按最近修改排序，默认显示开始新会话页面；支持侧边栏**多会话管理**（新建、切换、重命名、删除） |
| CLI `app` | 进入开始页，按启动目录匹配项目（唯一预选、多个待选、没有则引导创建），保留历史与未发送草稿，不自动创建空白会话 |
| CLI `chat` | 无初始问题时加载**最近一次会话历史**，实现断点续聊；带初始问题时从空白上下文开始 |
| CLI `ask` | **不加载历史**，每次独立执行 |

**上下文压缩：** 桌面端与 CLI 共用 `CodingAgent` 中的压缩策略。用户轮开始时以及同一轮内每次后续模型请求前，都会计算系统提示、历史、工具 schema 与动态提示的上下文占用；当占用超过窗口大小的 80% 且历史可切分时，旧消息由 LLM 总结并以 `context_snapshot` 行写入会话文件，最近消息窗口及 Assistant 工具调用与结果的配对保持不变。恢复时以此行为界，清空之前的消息并替换为摘要。token 统计优先采用 API 返回的 `total_tokens`，API 未返回 usage 时使用本地估算，避免压缩判断失效。

**Todo 持久化：** Todo 不作为对话消息写入 JSONL，而是保存在同 session 的 `.todos.json` 侧车中，因此上下文压缩不会丢失任务进度。写入使用临时文件和原子替换；侧车损坏或 schema 不兼容时保留原文件并只禁用该 session 的 Todo 能力，不影响普通聊天。删除 session 时会一起删除 Todo 侧车。

**会话元数据：** 每个 `.jsonl` 文件旁可存在 `.name`（会话名）、`.workspace`（工作区快照）、`.project`（项目 ID）、`.model`（模型选择）和 `.todos.json` 辅助文件；前四者由桌面端管理，Todo 文件由 CLI 与桌面端共享运行时读写。项目重命名只更新注册表，不改变 ID、会话历史、路径或正在运行的资源。

---

## 项目结构

```
src/main/kotlin/com/kzagent/kagent/
├── agent/
│   ├── AgentsInstructionsLoader.kt # 分层 AGENTS.md 加载
│   ├── CodingAgent.kt      # Agent 核心循环
│   ├── PromptBuilder.kt    # 系统提示词构建
│   ├── SessionReader.kt    # 会话历史读取
│   └── SessionWriter.kt    # 会话历史写入
├── cli/
│   └── Main.kt             # CLI：ask / chat 命令
├── desktop/
│   ├── DesktopApp.kt       # 桌面应用 UI（主界面、侧边栏、消息列表、审批弹窗）
│   ├── SessionManager.kt   # 多会话管理（新建、切换、改名、删除）
│   ├── SessionRepository.kt # 后台 IO 会话存储
│   ├── SettingsPanel.kt    # 设置面板（API Key、模型、URL、命令安装）
│   └── UserCommandInstaller.kt # 当前用户的 kza 命令与 PATH 安装
├── todo/
│   └── TodoStore.kt       # 分层 Todo、提醒状态和 session 侧车持久化
├── Main.kt                 # 根入口：无参数 chat；app 桌面；ask/chat CLI
├── AgentRuntimeFactory.kt  # 共享运行时创建
├── config/
│   └── AppConfig.kt        # 配置加载（AppConfigLoader）、保存（ConfigWriter）与密钥脱敏
├── llm/
│   ├── DeepSeekClient.kt   # OpenAI-compatible 多 Provider API 客户端
│   ├── ModelCatalogService.kt # DeepSeek / OpenRouter 模型目录
│   ├── DeepSeekApi.kt      # Retrofit 接口与 OkHttp 客户端工厂
│   └── Messages.kt         # 消息模型定义
└── tools/
    ├── Tool.kt             # 工具定义、注册表、JSON Schema 构建
    ├── LocalTools.kt       # 本地及网页工具注册
    ├── Approval.kt         # 通用审批模式、风险分析、静态规则与审批 Agent
    ├── PathGuard.kt        # 路径安全守卫
    ├── TextFileCodec.kt    # 多编码文本文件读写（UTF-8/16/32、GBK、Windows-1252）
    ├── UnifiedPatch.kt     # Git unified diff 解析与应用引擎
    ├── ToolQuota.kt        # 工具调用配额系统（含自动扩容）
    └── WebPageService.kt   # 静态网页请求、解析、安全校验与正文提取
```

---

## 配置参考

### 用户配置文件 `kzagent/config.json`

```json
{
  "providers": [
    {
      "id": "deepseek",
      "name": "DeepSeek",
      "kind": "DEEPSEEK",
      "apiKey": "sk-xxxxxxxxxxxxxxxx",
      "baseUrl": "https://api.deepseek.com"
    },
    {
      "id": "openrouter",
      "name": "OpenRouter",
      "kind": "OPENROUTER",
      "apiKey": "sk-or-xxxxxxxxxxxxxxxx",
      "baseUrl": "https://openrouter.ai/api/v1"
    },
    {
      "id": "mimocode",
      "name": "MiMo Code",
      "kind": "MIMOCODE",
      "apiKey": "sk-mimo-xxxxxxxxxxxxxxxx",
      "baseUrl": "https://api.xiaomimimo.com/v1"
    },
    {
      "id": "custom",
      "name": "自定义",
      "kind": "OPENAI_COMPATIBLE",
      "apiKey": "sk-xxxxxxxxxxxxxxxx",
      "baseUrl": "https://api.example.com/v1"
    }
  ],
  "defaultModel": {
    "provider": "deepseek",
    "modelId": "deepseek-v4-pro"
  },
  "sensitivePathProtection": false,
  "contextWindowSize": 1000000,
  "approvalMode": "AUTO"
}
```

`providers` 列表可以包含任意数量的 provider，`kind` 取 `DEEPSEEK` / `OPENROUTER` /
`MIMOCODE` / `OPENAI_COMPATIBLE`。旧版 `config.properties` 会自动迁移为上述 JSON 格式。

### 环境变量

```bash
DEEPSEEK_API_KEY=sk-xxxxxxxxxxxxxxxx    # JSON 中未配置 DeepSeek 时生效
OPENROUTER_API_KEY=sk-or-xxxxxxxxxxxx   # JSON 中未配置 OpenRouter 时生效
MIMOCODE_API_KEY=sk-mimo-xxxxxxxxxxxx   # JSON 中未配置 MiMo Code 时生效
```

---

## 技术栈

| 技术 | 用途 |
|------|------|
| **Kotlin 2.5.0** + **JVM 21**（Release 分发内置 **JDK 25**） | 开发语言与运行时 |
| **Compose Desktop 1.13.0**（含 **AOT Cache**） | 桌面应用 UI、AOT 启动加速与原生打包 |
| **BossTerm 1.2.185 / PTY4J 0.14.0** | 会话底部交互终端、VT 解析和原生 PTY |
| **Gradle** | 构建工具 |
| **kotlinx-coroutines 1.11.0** | 异步编程（协程） |
| **kotlinx-serialization 1.13.0** | JSON 序列化/反序列化 |
| **OkHttp 5.5.1** | Provider API 与静态网页的可取消网络请求、受控重定向和压缩传输 |
| **KMP Updater v0.5.0** | 桌面端更新检测、应用内流式下载、SHA-256/SHA-512 校验与 Linux DEB 安装 |
| **Jsoup 1.24.1** | HTML/XML 解析、清理和链接解析 |
| **DeepSeek / OpenRouter API** (OpenAI 兼容) | 可切换的 LLM 推理后端与模型目录 |

---

## 开发

```bash
# 构建项目
./gradlew build

# 运行测试
./gradlew test

# 独立终端 PoC（原生 PTY / Compose 组件 / 自动退出 smoke）
./gradlew -p poc/bossterm test uiTest runPoc -PpocSmoke

# 运行（需先配置 API Key）
./gradlew run --args="ask \"你好\""
```

可在图形环境运行 `./gradlew verifyDesktopErrorWindow`（Windows 使用 `.\gradlew.bat verifyDesktopErrorWindow`），通过主动注入主界面和报错窗口的渲染异常，验证独立弹窗、窗口缩放、脱敏复制、关闭应用和原生兜底。

---

BossTerm 的结果与平台边界见 [PoC 验证记录](docs/bossterm-poc-validation.html)。

## License

本项目为开源工具。

### 流式响应中断与续聊

模型响应缺少 `[DONE]` 时不会保存或执行该响应中的不完整工具调用。Agent 的缓冲请求会对以下可重试故障最多尝试 4 次，采用带随机抖动的指数退避（基准间隔 500 ms、1000 ms、2000 ms，收到 HTTP `Retry-After` 时优先遵循服务端建议并封顶 30 秒）：
- HTTP `408`、`429`、`500`、`502`、`503`、`504`、`529`
- SSE 流内返回上述可重试状态码的 `error` 事件
- HTTP 200、`text/event-stream` 的提前结束（缺少 `[DONE]`）
- 非 TLS 证书类的瞬态网络 `IOException`

流式请求默认附带 `stream_options: {"include_usage": true}` 以获取服务端精确 token 用量；若特定模型不支持自定义 `temperature`（如推理模型或目录标注不支持）或第三方端点返回 HTTP 400 拒绝 `stream_options` / `temperature`，客户端会自动记住并降级重发一次。已经完成的工具不会因请求重试再次执行。直接使用流式回调的调用保持单次请求，避免重复输出。

失败诊断写入应用数据目录的 `provider-stream.log`，仅包含 HTTP 状态、chunk 数、内容长度、工具数量、结束原因、请求 ID 和流读取耗时，不记录正文或密钥。桌面会话失败也会写入 `desktop.log`。续聊前重新加载已持久化的会话历史，因此失败前已完成的工具结果会保留。

## Skills 管理

桌面侧栏的 **Skills** 页面用于管理已安装技能。支持名称/描述搜索、来源和状态筛选、查看元数据与只读 `SKILL.md`、总开关及按名称启停。被同名项覆盖、已禁用和加载失败的条目也会显示。

- 安装仍通过聊天完成，例如「安装这个目录中的 skill」。安装后点击页面「刷新」，让下一轮对话加载新技能。
- 「加载目录」展示默认用户目录，并支持添加或移除额外扫描目录。移除目录只取消加载，不删除文件。
- 同名技能优先级为内置、默认用户目录、额外目录配置顺序；同一目录按路径排序。禁用按技能名称生效，总开关不会清空单项偏好。
- 默认目录中的用户技能可确认卸载，兼容 macOS `/var` 等祖先目录别名；内置、额外目录、技能根目录或技能目录本身的链接不可删除，卸载遇到内部链接也会拒绝继续。运行中有会话时不能卸载。
- 页面修改自动保存到现有 `skills.enabled`、`skills.disabled`、`skills.extraDirectories` 配置。已有对话会在下一次发送前重建运行时，保留会话历史和压缩摘要，不中断正在运行的轮次。重建失败会保留输入以便重试。
- CLI 继续在启动时读取技能快照；桌面外安装或编辑技能后请点击「刷新」。


## MCP 工具

侧栏 **MCP** 支持注册本地 stdio 和远端 Streamable HTTP Server。CLI、桌面端共享工具发现、审批和执行实现；配置独立保存在应用数据目录的 `mcp.json`，无需先配置模型即可添加或测试 Server。

```sh
kza mcp add browser --stdio -- node /absolute/path/to/server.js
kza mcp test browser
kza mcp enable browser
kza mcp list
kza mcp tools browser
kza mcp disable browser
kza mcp remove browser
kza mcp add knowledge --http https://mcp.example.com/mcp
kza mcp import /path/to/mcp-config.json
```

新增或导入的 Server 默认禁用。保存配置不会启动程序或连接网络；“测试连接”/`mcp test` 会实际连接、协商和完整发现工具，结束后关闭临时连接。启用后，在会话下一轮发送前准备工具；编辑、禁用、工具列表变化均在下轮生效，正在执行的轮次保持工具快照。桌面可查看当前会话状态与上次测试结果，按工具禁用、编辑及删除注册。

`mcp.json` 示例（路径与域名为占位）：

```json
{
  "mcpServers": {
    "browser": {
      "type": "stdio",
      "enabled": false,
      "command": "node",
      "args": ["/absolute/path/to/server.js"],
      "cwd": "${workspace}",
      "env": { "SERVICE_TOKEN": "${env:SERVICE_TOKEN}" },
      "disabledTools": [],
      "connectTimeoutSeconds": 15,
      "callTimeoutSeconds": 60
    },
    "knowledge": {
      "type": "streamable_http",
      "enabled": false,
      "url": "https://mcp.example.com/mcp",
      "headers": { "Authorization": "Bearer ${env:KNOWLEDGE_TOKEN}" }
    }
  }
}
```

- ID 使用 1–24 位小写字母、数字或连字符，以字母开头。Server 的 `displayName` 可选，`disabledTools` 按原始工具名匹配。
- stdio 直接运行可执行文件，参数为 JSON 数组；继承宿主环境后覆盖 `env`。工作目录默认当前会话工作区，也可设置绝对路径。Windows 的 `.cmd/.bat` 请显式配置 `cmd.exe` 参数；桌面启动缺少终端 PATH 时填写程序绝对路径。
- `env` 和 `headers` 值支持 `${env:NAME}`，缺失变量会使该 Server 不可用。环境引用不会把凭据写进配置；不要将密钥放入 URL 或命令参数。远端需要 HTTPS，本地 loopback 可使用 HTTP。
- 连接/发现默认超时 15 秒（1–120 秒），调用默认 60 秒（1–3600 秒）。单 Server 故障不影响内置工具及其他 Server。
- 工具沿用 MANUAL / AUTO / FULL 审批语义；MANUAL 逐次询问，AUTO 由审批 Agent 判断，FULL 完全放行。Server 的只读等 annotations 仅供参考，不能自动免审批。每次调用沿用工具配额，默认 1 积分。
- 模型函数名为 `mcp_<serverId>_<toolAlias>`；工具描述与结果包含 Server 和原始工具名。结果以文字及完整的 structuredContent JSON 回传，超长结果裁剪，二进制内容不写入聊天记录。
- MCP 工具定义预算为 `min(16000, contextWindowSize × 10%)` 估算 tokens；超预算时整组 MCP 工具本轮暂停，禁用不需要的工具后再试。

### MCP 限制

支持 MCP 2025-11-25、2025-06-18、2025-03-26，以及 stdio 的 2024-11-05（适配当前 open-browser-control）；不支持 2026-07-28-only Server、旧式 HTTP+SSE、OAuth 登录、Tasks-required、sampling/elicitation、resources/prompts 浏览与完整多模态结果。stdio 是当前用户权限的外部进程，cwd/roots 不是文件沙箱；各会话连接独立。停止或超时会尝试取消并丢弃连接，但不保证远端副作用回滚，也不自动重放调用。

使用当前已注册 Server 检查优化后的 Release 连接路径：

```sh
./gradlew verifyReleaseMcp -PmcpServerId=browser
```

可用 [MCP spec](docs/mcp-tools-spec.html) 查看协议选型、连接归属及验收约定。
