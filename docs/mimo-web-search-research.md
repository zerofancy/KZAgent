# MiMo API 能力调研：Responses API 与服务端工具（web_search）

> 调研时间：2026-12（两轮会话）。第一轮「文档站抓取 + 端点探测」，第二轮「浏览器复核 + 真实 Key 实测」。
> 所有结论均带证据；配套交接记录见仓库根 `HANDOFF.md`。

## 1. 原始问题

很多 Agent 用 OpenAI Responses API 接入，本项目用的是 Chat Completions。两者区别？
Responses 是否默认带服务端工具（如网页检索）？当前使用的 **MiMo API 是否支持 Responses
请求、支持哪些服务端工具**？

## 2. 本项目现状

- 走 OpenAI 兼容 **Chat Completions**：`POST {baseUrl}/chat/completions`，
  实现于 `src/main/kotlin/com/kzagent/kagent/llm/DeepSeekClient.kt`（`OpenAiCompatibleClient`）。
- Agent 循环在客户端：`CodingAgent` 本地执行工具并回填 `role=tool` 消息；
  JSONL 会话、上下文压缩、token 估算都依赖 `AgentMessage`。
- MiMo 预设：`ProviderKind.MIMOCODE`，baseUrl `https://api.xiaomimimo.com/v1`。

## 3. 调研结论

### 3.1 MiMo 支持 Responses API，但为「有限兼容」

- 端点 `POST https://api.xiaomimimo.com/v1/responses`，真实请求实测 **200**（非流式 + 流式均成功）。
- 官方文档：https://mimo.mi.com/docs/zh-CN/api/chat/responses-post
- 限制（文档原文 + 浏览器复核一致）：
  - **不支持** `background`、`previous_response_id`、`context_management`
    → **无服务端状态**，每次仍须带全量 `input`；
  - 未定义参数会被过滤并可能返回请求异常；
  - `tool_choice` 只有 `auto`（传其他值后端直接移除）；
  - `tools` 仅支持 `function` / `custom` / `namespace`，
    **没有 web_search / file_search / code_interpreter 等内置服务端工具**
    （文档页 0 次出现 web_search）；
  - 支持模型：`mimo-v2.6-flash`、`mimo-v2.6-pro`、`mimo-v2.6-pro-ultraspeed`；
  - `reasoning.effort`：`none` 关思考，其余档位行为一致（暂未区分强度）。

### 3.2 服务端工具只有 Chat Completions 上的 web_search 插件

- 文档：https://mimo.mi.com/docs/zh-CN/quick-start/usage-guide/text-generation/tool-calling/web-search
- 形态：`tools: [{"type":"web_search","max_keyword":3,"force_search":true,"limit":1,
  "user_location":{...}}]` + `tool_choice="auto"`，走 chat/completions。
- **服务端执行**：客户端无需回填 tool 结果；返回 `annotations`（url_citation 引用数组）
  与 `usage.web_search_usage: {tool_usage, page_usage}`。
- **需在控制台开通插件**：https://mimo.mi.com/platform/console/plugin
- **实测未开通时的行为**：`chat/completions` 带该工具直接 **400**，
  `param: "web search tool found in the request body, but webSearchEnabled is false"`。

### 3.3 定价与控制台状态（浏览器复核，登录态内容）

- **联网搜索插件定价**（价格页 https://mimo.mi.com/docs/price/pay-as-you-go，更新于 2026-11-18）：
  - 国内联网服务 **¥16 / 1000 次**（含网页搜索 + 网页解析）；
  - 海外联网服务 **$5 / 1000 次**；
  - **按调用次数独立计费，不含在 Token 价格中**。
- **控制台插件管理页**：全站仅 1 个插件「Web Search」，适用模型为 v2.6 全系
  （pro / flash / pro-ultraspeed），更新时间 2026-03-05，
  **当前账号状态 Disabled（未开通）**。调研过程中未替用户点击开通（涉及计费）。

### 3.4 真实请求实测（脚本 `mimo_responses_probe.sh`，Key 未回显）

- `GET /v1/models` → 200：`mimo-v2.6-flash/pro/pro-ultraspeed` 在列；
  `mimo-v2.5-pro`、`mimo-v2.5` 已消失（仅剩 `mimo-v2.5-asr`/`-tts*` 音频模型）。
- `POST /v1/responses` 非流式 → 200：`output` item 实测为
  `type:"reasoning"`（`content[].type:"reasoning_text"`）与 `type:"message"`
  （`content[].type:"output_text"`、`annotations:[]`）；顶层有 `output_text`；
  `usage` 含 `input/output/total_tokens` 与 `reasoning_tokens`。
- `POST /v1/responses` 流式 → 200，事件序列：
  `response.created` → `response.in_progress` → `response.output_item.added` →
  `response.content_part.added` → `response.reasoning_text.delta/.done` →
  `response.output_text.delta/.done` → `response.output_item.done` → `response.completed`。
  与文档一致（item 自身的 `type` 字段也会出现在 data 行中）。

### 3.5 回答原始问题

1. Responses 与 Chat Completions 的核心区别：Responses 有结构化 `output` item、
   更细的流式事件、`text.format` 结构化输出；Chat Completions 是纯 `choices[].message`。
2. **Responses 并不默认带服务端工具**——OpenAI 侧的 web_search 等是显式传入的内置工具，
   而 **MiMo 的 Responses 端点完全不提供任何内置服务端工具**。
3. MiMo 的服务端工具**只有 chat/completions 上的 web_search 插件**，需控制台开通、按次计费。
4. **不建议为 MiMo 单独接入 `/v1/responses`**：无状态持久化、无内置工具，
   相比 Chat Completions 仅多结构化输出与更细事件，除非需要 `text.format`。
   本项目继续走 Chat Completions 即可。

## 4. 让本项目支持 web_search 的实现方案

### 0. 前提（非代码）

- 用户先在控制台开通 Web Search 插件；代码需把 400 `webSearchEnabled is false`
  映射为明确提示（附控制台开通链接），而非裸抛 Param Incorrect。
- 计费提示：¥16/1000 次（国内）、$5/1000 次（海外）。

### 1. 请求构造（改动最小）

- `ChatCompletionRequest.tools` 已是 `List<JsonObject>?`（`Messages.kt`），
  在 `OpenAiCompatibleClient` 拼装时追加 `{"type":"web_search",...}`，
  `tool_choice` 设为 `auto`。
- `web_search` **服务端执行**，不会回传 `tool_calls`，因此 `CodingAgent` 的本地工具
  循环无需改动；只需确保不把它当作本地工具去匹配 handler。

### 2. 响应解析（当前缺失）

- `ResponseMessage` 需新增 `annotations: List<UrlCitation>?`
  （`{type:"url_citation", start_index, end_index, url, title}`）；
- `ResponseUsage` 需扩展 `web_search_usage: {tool_usage, page_usage}`。

### 3. 数据模型同步（AGENTS.md 强制项）

`AgentMessage.Assistant` 新增 `annotations` 字段时，必须同步检查：
API 序列化、JSONL 会话读写（旧会话默认值兼容）、上下文压缩、token 估算、
桌面消息展示五处。

### 4. 展示

- 桌面端：消息组件渲染引用角标/链接列表（Fluent 风格，双主题可读）；
- CLI：回答末尾附 `[1] url` 来源行；
- `usage.web_search_usage` 非零时显示「本次联网搜索：N 次调用 / M 页」。

### 5. 配置开关（控费关键）

- 新增 `webSearchEnabled`（默认 false）+ `maxKeyword`/`limit` 配置；
- 触发策略：`force_search=true`（每次都搜）或由服务端意图识别自动触发；
- 设置入口：桌面设置页 + CLI 配置；同步 README。

### 6. 测试

- 开关开/关时请求体差异单测（关闭时零影响）；
- `annotations`、`web_search_usage` 解析单测；
- 未开通 400 → 错误提示映射单测；
- JSONL 旧会话无 annotations 字段的兼容读取；
- 提交前 `./gradlew test`。

建议分两批：先 1→2→3→6 打通「无展示的最小闭环」，再做 4→5。

## 5. 相关变更记录

- `AppConfig.DEFAULT_MIMO_MODEL` 已改为 `mimo-v2.6-pro`
  （`mimo-v2.5-pro` 于 2026-10-21 10:00 下线，模型名失效），`./gradlew test` 通过。
- 调研产物：`mimo_responses_probe.sh`、`mimo_probe_out/`（未跟踪、不含 Key，可删除）。

## 6. 红线遵守

- 全程未读取/输出 API Key：Key 仅由用户本地脚本读入 shell 变量，
  日志与对话中未出现 Key 内容。
