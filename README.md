# Agent2API for Android

把桌面端 Agent2API 的**网关内核**搬到 Android：本机跑一个 OpenAI / Anthropic / Responses 兼容的 HTTP 网关，
用多账号轮转把请求转发到上游，并保留桌面版的供应商插件能力。

## 这是什么

- 手机端直接承载网关：前台服务 + 本地 HTTP 服务（默认 `0.0.0.0:3065`），同一局域网的其他设备都能调用。
- 多种入口协议：OpenAI Chat / Responses（含 WebSocket）、Anthropic Messages、Google Gemini、Claude Desktop 3P、图片 / 重排 / 嵌入 / 语音 / 决策、Ollama 探针与对话等，详见下方「协议支持」。
- 上游协议可选 OpenAI Chat / OpenAI Responses / Anthropic Messages，按供应商配置切换，并在必要时做协议互转。
- 账号、网关 Key、模型绑定、请求日志全部落 SQLite，密钥用 Android Keystore 派生的 AES-GCM 加密。

## 功能一览

- **仪表盘**：网关起停、OpenAI / Anthropic 兼容地址（一键复制）、今日请求与 token、近 7 天趋势、近 30 天汇总（请求数、成功率、输入 / 输出 / 总 tokens）、近一年请求热力图（53 周 × 7 天，按当日请求数分 4 档）、缓存命中率（口径同桌面：缓存读取 / 输入 tokens，不夹取到 100%）、按模型 / 上游用量、导出 CSV（明细与日汇总均含缓存读取 / 写入 tokens）。服务端 usage 会原样透传上游的 `prompt_tokens_details.cached_tokens`、`input_tokens_details.cached_tokens` / `cache_read_input_tokens` / `cache_creation_input_tokens` 等缓存别名（含 Claude / Responses 上游与插件上游），Requests 统计同时落 `cacheReadTokens` / `cacheCreationTokens`。
- **账号**：OpenAI 兼容账号（名称 / 上游地址 / 协议 / 附加请求头 / 优先级），以及 WASM 插件账号；支持启用停用、优先级调整、连通性测试、余额额度查询。
- **插件**：内置官方插件目录与发布包下载，可安装本地 zip / 插件源；提供托管登录、短信登录、交互式登录（含极验 / 阿里云人机验证）与库库客户端 Cookie 库导入等账号接入流程。
- **模型**：模型绑定（对外模型名可挂在任意提供商上、同名多条候选按优先级故障转移）、**从已启用账号同步模型目录**（保留已有的启用开关与优先级）、默认模型、按模型的近 200 条请求用量。
- **网关 Key**：名称 / 模型白名单 / 到期时间的创建与编辑，最近使用时间，启用停用与删除。
- **日志**：按模型 / 上游 / Key 过滤、只看失败、展开单条详情（请求 ID、状态码、尝试次数、耗时）、一键清空。
- **设置**：监听地址与端口、上游出口代理（HTTP / SOCKS5，网关与插件市场 / 插件下载 / 插件运行时网络一并生效）、开机自启、请求日志保留策略、用量上报、配置备份导出与恢复。

## 快速开始（构建）

```powershell
$env:JAVA_HOME = "C:\Program Files\Java\jdk-17.0.4"
$env:ANDROID_HOME = "C:\Users\<you>\AppData\Local\Android\Sdk"
gradle :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`（约 13 MB）。安装后在「仪表盘 → 启动」拉起网关，
再在「账号」里添加账号或安装供应商插件。

## 协议支持

| 入口 | 路径 | 说明 |
| --- | --- | --- |
| OpenAI Chat | `POST /v1/chat/completions` | 含流式 `stream: true` |
| OpenAI Responses | `POST /v1/responses`、`WS /v1/responses` | 含流式事件与 `previous_response_id` 会话续写；WebSocket 入口为 Android 新增（手机端长连接省电），支持 `response.create` 文本帧、`previous_response_id` 仅认本连接历史、`generate:false` 预热，普通 GET 回 426 |
| Anthropic Messages | `POST /v1/messages` | 含 `anthropic-version` 校验 |
| 计数 | `POST /v1/messages/count_tokens`、`POST /v1/chat/completions/count_tokens`、`POST /v1/responses/count_tokens`、`POST /claude-desktop/v1/messages/count_tokens` | 估算 token 数，不调上游；Claude Desktop 入口同样先还原编码路由模型 ID |
| OpenAI Embeddings | `POST /v1/embeddings` | 校验规则与桌面版一致，响应体原样透传；Anthropic 协议上游回 501 |
| Rerank 重排 | `POST /v1/rerank` | 校验规则与桌面版一致（多模态 query/documents、top_n/rank_fields 等），响应体原样透传 |
| 图片生成 / 编辑 | `POST /v1/images/generations`、`POST /v1/images/edits`、`GET /v1/images/files/{id}` | 非流式，校验规则与桌面版一致；`model` 可省略，缺省时按模型目录顺序自动挑选第一个「适配器声明支持该操作且 Provider 已启用」的图片模型（无候选回 503，同样受网关 Key 的模型名单限制；对齐桌面版 `resolve_model`）。编辑支持 multipart（`image`/`image[]` 等字段）与 JSON `images[].image_url`；参考图接受 `data:image/...;base64` 内联图与无凭证的 http(s) 外链——外链由安全下载器回源（仅公网地址、不带账号凭证与 Cookie、最多 4 次跳转、单张 ≤32 MiB、总时限 15 秒），下载或校验失败按桌面版口径回 400，单张仍限 10 MiB。生成结果按桌面版 `image_output` 归一：`b64_json` 校验后内联返回（标准 base64），`response_format=url` 时无转码需求的上游链接原样透传，内联/需转码的图片写入内存短期缓存（默认 128 MiB、1 小时过期、`AGENT2API_IMAGE_CACHE_MB` 可调，淘汰最久未用）并改写为 `{网关}/v1/images/files/{id}`——该下载链接免网关鉴权、响应只带 `Content-Type` / `Cache-Control: private, no-store` / `X-Content-Type-Options: nosniff`，失效统一 404；`output_format`（png/jpeg/webp）与 `output_compression`（仅 jpeg）通过 `BitmapFactory`/`Bitmap.compress` 转码 |
| 语音合成 | `POST /v1/audio/speech` | OpenAI 兼容入站（`input`/`voice`/`response_format`/`speed`/`instructions`），上游返回的音频字节与 content-type 原样透传；桌面版无此入口，属 Android 新增能力（手机端离线朗读、听书等场景） |
| 语音转写 / 翻译 | `POST /v1/audio/transcriptions`、`POST /v1/audio/translations` | multipart 上传音频（`file` 必填，≤25MB），`model`/`prompt`/`response_format`/`temperature`（转写另有 `language`）校验后转给上游，返回的 json/text/srt/vtt 字节与 content-type 原样透传；桌面版同样无此入口，属 Android 新增能力 |
| 决策模型 | `POST /v1/decisions`、`POST /v1/systemone` | 与桌面版一致的决策入口：客户端协议由路由决定，账号的「上游协议」可配成 Decisions / System One，两者不一致时自动双向翻译（`input`↔`state`、`questions` 数组↔对象、`answers` 回程翻译）；校验规则逐条对齐源项目，火山方舟的 System One 自动补 `ark-beta-systemone-api` |
| 模型列表 | `GET /v1/models` | 兼容 OpenAI 与 Anthropic 两种展示 |
| Claude Desktop 3P | `GET /claude-desktop/v1/models`、`POST /claude-desktop/v1/messages`、`POST /claude-desktop/v1/messages/count_tokens` | 供 Claude Desktop 的 3P 自定义上游使用：模型列表里的非 Claude 模型会编码成 `claude-fable-a2a-<hex>x` 路由 ID，对话与计数入口再解码还原；请求里的 `[1m]` 后缀会被剥掉，未知的编码 ID 直接 404 |
| Google Gemini | `GET /v1beta/models`、`GET /v1beta/models/{model}`、`POST /v1beta/models/{model}:generateContent`、`POST /v1beta/models/{model}:streamGenerateContent`、`POST /v1beta/models/{model}:countTokens` | Gemini 原生入口：`contents`/`systemInstruction`/`functionCall`/`inlineData` 与 OpenAI 口径互转，错误统一 `{error:{code,message,status}}` 信封；Key 支持 `?key=` 或 `x-goog-api-key`（不区分大小写）；流式入口默认输出 JSON 数组流，带 `?alt=sse` 时输出 SSE（每帧 `data: <json>`，无 `event:` 行） |
| 健康检查 | `GET /health` | 免鉴权 |
| Ollama 探针 | `GET /api/version`、`GET /api/tags`、`GET /api/ps`、`POST /api/show` | 免鉴权只读，带 Key 时按模型名单过滤 |
| Ollama 对话 / 补全 | `POST /api/chat`、`POST /api/generate` | 请求转 OpenAI 口径复用主链路；`stream` 缺省为 true，流式回 NDJSON；`generate` 的 `format`（`json` / JSON Schema）映射为 `response_format` |
| Ollama 嵌入 | `POST /api/embed`、`POST /api/embeddings` | 请求转 OpenAI `/v1/embeddings` 口径后复用嵌入链路（同样走账号池、冷却与用量统计）；`/api/embed` 返回 `{model, embeddings}` 并按 `index` 排序、附带 `prompt_eval_count`，`/api/embeddings` 为旧版单条 `{model, embedding}` |

鉴权支持 `Authorization: Bearer <key>`、`x-api-key` 与 `?key=`，与桌面版一致。
`POST /openai/v1/chat/completions` 与 `/v1/chat/completions` 等价（部分客户端固定用前者）。

## 插件兼容

Android 端用 [Chicory](https://github.com/dylibso/chicory) 在 JVM 内运行桌面版的 WASM 供应商插件，
宿主实现 `agent2api.call/read`、`http.*`、`account.*`、`store.*`、`ledger.*`、`settings.*`、`state.*`、`stream.*`、`lock.*`、`random.bytes` 等接口。
其中 `protocol.*`（chat 请求 ↔ Anthropic Messages、Anthropic SSE → chat SSE）与 `verification.lease.*`（领取验证租约登记）已实现，`zcode` / `zcode-intl` 的套餐池通道因此可用；
声明 `verification.account.v1` 的插件账号在「账号」页有「验证码」入口，可查看/提交/清空模型验证码池（阿里云滑块 → `captcha.push`）。
声明 `verification.claim.v1` 的插件账号（`zcode` / `zcode-intl`）还有「领取」入口：`claim.preview` 列出每日签到套餐，点「领取」后（官方启用验证时先过阿里云滑块）带验证结果提交 `claim.claim`。
插件安装后即可像内置供应商一样添加账号并转发请求。兼容性矩阵见 [docs/plugin-support.md](docs/plugin-support.md)。

## 目录结构

| 模块 | 职责 |
| --- | --- |
| `gateway-core` | 模型解析、路由、冷却、错误体、响应编码 |
| `provider-api` | 供应商契约（元数据、能力、请求计划、流块） |
| `provider-openai-compat` | OpenAI Chat / Responses / Anthropic 上游适配 |
| `gateway-http` | Ktor 服务与路由、SSE、鉴权、请求管线 |
| `provider-wasm` | WASM 运行时与插件包解析（Chicory） |
| `data` | Room 数据库、Keystore 密钥封装、存储门面 |
| `service` | 前台服务、运行时装配、插件宿主与登录协调、备份与用量上报 |
| `work` | WorkManager 后台任务 |
| `ui` | Jetpack Compose 界面 |
| `app` | 应用入口与依赖装配 |

## 测试

```powershell
gradle :gateway-core:test :provider-api:test :provider-openai-compat:test :gateway-http:test :data:test :service:test :provider-wasm:test
```

单测覆盖协议互转、路由与冷却、SSE 编码、鉴权、存储与插件包解析等。

## 已知限制

- 插件中依赖桌面子系统（统一下载器、原生 helper）的能力暂不可用，界面会明确提示缺少哪些能力；插件页的「能力」按钮会逐项列出已实现 / 兼容占位 / 缺失的能力。
- 托管登录（`login.managed.v1`）与本机回环回调（`login.loopback.v1`）已实现，手机浏览器授权后由宿主把回调交给插件；
  Kiro 的两阶段 PKCE 登录（`login.kiro.exchange`）已移植，授权链接的 state/PKCE 与兑换正文字段都会校验，
  门户回调选择登录方式后由 `login.loopback.kiro.advance` 换一个新端口、新 state 的 AWS 阶段租约继续授权。
- Kiro 的外部 IdP 续期（`credential.kiro-external-refresh.v1`）已实现：宿主只用账号里保存的 token 端点、
  clientId、refresh 做 `refresh_token` 交换（https:443、不跟随重定向、响应限 128 KiB），
  并用一次性 stamp 防止在插件未落盘时重复消费；该插件的 `requires` 目前已全部满足。
- WASM 插件里的 `native.call` 特权能力（例如需要宿主实现专属回合的上游）尚未实现。
- 桌面的「工具服务」整层（网络搜索 `/api/web-search`、`/skill/web-search`、MCP 服务 `/mcp/web-search|vision|image-generation` 等路由，以及它们的配置页）尚未移植，这些路径当前落到 404 兜底；源项目 3.6.11-beta.1 中不存在的路径（如 `/v1/realtime*`、`/v1/gateway/*`、`/v1/metrics`、`/v1/session/*`、`/v1/internal/*`、`/v1/responses/{id}`）同样回 404。
- `zcode` / `zcode-intl` 的套餐池通道已可用（`protocol.convert.v1` 与 `verification.lease.*`），账号页的「验证码」入口可管理模型验证码池（`captcha.stats`、`claim.captcha-config`、`captcha.push`、`captcha.cancel`），「领取」入口可查看并手动领取每日签到套餐（`claim.preview`、`claim.captcha-config`、`claim.claim`）；桌面端的自动领取 / 等待式「领取验证」（`claim.verification.poll` / `claim.verification.complete`）未移植。
- 真机验证以雷电模拟器（Android 9）为主，更高版本未做全量回归。

## 许可

与上游项目一致（AGPL-3.0）。上游仓库：[logictech-gsdt/Agent2API-Android](https://github.com/logictech-gsdt/Agent2API-Android)。
