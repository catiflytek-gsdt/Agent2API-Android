# WASM 提供商插件在安卓端的支持矩阵

安卓版与桌面端共用同一套提供商 WASM 插件（`agent2api-wasm-<id>`，ABI 版本 1）。宿主的 manifest 能力（`requires`）决定插件能否启动；缺失能力会在插件页红色列出并禁止自检。每个提供商右侧的「能力」按钮会逐项列出所声明的宿主能力与状态（已实现 / 兼容占位 / 缺失）及原因，方便判断某家为什么只能登录不能聊天。

当前 **31 / 34** 家能力齐全（`requires` 无缺口），其中 `accio`、`accio-cn`、`atomcode`、`lobsterai`、`modelscope`、`modelscope-intl`、`officeace`、`cline-free` 等只用宿主通用协议；其余家额外声明了登录或桌面端能力，安卓端以「已实现 / 兼容占位」方式逐个放行，仍有 **3 家**存在缺口（`antigravity`、`catpaw`、`doubaowork`）。

宿主已声明的能力（45）：http.v1、http.timeout.v1、accounts.cas.v1、accounts.identity.v1、clock.v1、random.v1、catalog.v1、catalog.accounts.v1、errors.v1、state.v1、settings.v1、settings.schema.v1、chat.stream.v1、resources.v1、runtime.architecture.v1、login.forms.v1、login.interaction.v1、login.callback.v1、login.sms.v1、login.sms.alicom4.v1、login.managed.v1、login.loopback.v1、credential.kiro-external-refresh.v1、request.context.v1、runtime.platform.v1、locks.v1、sessions.v1、runtime.client-fingerprint.v1、resources.fetch-public.v1、http.account-origin.v1、checkin.rolling.v1、tasks.v1、images.v1、protocol.convert.v1、native.helpers.v1、desktop.credentials.v1、desktop.launch.v1、login.codearts.v1、http.codearts-session.v1、login.captcha.geetest.v1、login.captcha.alicom4.v1、login.captcha.aliyun.v1、resources.cookie-file.v1、verification.account.v1、verification.claim.v1。

> `checkin.rolling.v1`、`tasks.v1`、`images.v1` 属于宿主承担契约的能力：安卓端没有签到、任务、生图入口，插件不会在这些路径上被调用。对纯聊天场景是安全的，但不等于完整实现。`protocol.convert.v1` 已由宿主实现（见下方 `WasmProtocolConverters` 说明）。

> `native.helpers.v1`、`desktop.credentials.v1`、`desktop.launch.v1` 属于**兼容占位**：声明它们只是让插件能通过能力协商启动；一旦插件真的走到「导入桌面本机登录态」「拉起桌面客户端」「原生辅助轮换」这些路径，宿主会返回 `native_helper_unavailable`（账号对话框里提示改用令牌登录或网页登录）。因此这些家可以加载、可以用令牌/网页登录、可以聊天，但**不能**从桌面客户端导入现成登录态。

> `crypto.monkeycode-cap.v1` 已按桌面 `plugin_host/wasm/monkeycode_cap.rs` 的算法真实实现（`MonkeycodeCap`：FNV-1a + xorshift32 生成 salt/target、SHA-256 搜索 nonce、最多 2 路并发、60 秒预算与取消标记），`monkeycode` / `monkeycode-intl` 因此能完成聊天前的计算验证。`http.managed-task.v1` 只是**兼容占位**（桌面端同样未开放 `managed_task` 执行 ABI，插件的聊天流走自身 `http.*` 与 `stream.*`，不依赖托管任务）；若插件真的发起托管任务调用，宿主会返回明确的不可用提示。

> 宿主 ABI 已对齐桌面 3.6.11 的现役方法名：`random.bytes`（`random.v1`，1–256 字节、标准 Base64）、`account.update`（`accounts.cas.v1` 的期望值 CAS 写回：`expect` 与当前凭据不一致返回 `{updated:false}` 而非报错，支持对象与旧版 JSON 字符串两种形态，写入新凭据并同步 `public.name`；写入前按桌面 `public_view.rs` 校验公开视图——凭据/令牌字段只允许布尔存在性、非负时间戳、≤6 位尾号，公开字段不得夹带令牌原文，否则报「插件公开视图包含受保护内容或字段类型无效」）、`ledger.get` / `ledger.put`（`accounts.cas.v1`，kind 名 1–80 字符、value ≤64 KiB）。`settings.get` / `settings.set` 的 key 须非空且 ≤128 字符（「插件设置名称无效」）；`session.*` 的 id 须非空且 ≤256 字符，`session.put` 的 value 序列化后 ≤64 KiB（「插件临时会话超过限额」），`ttl_ms` 缺省 5 分钟并夹在 1 秒–15 分钟。旧版 `store.*` 方法名仍保留兼容。依赖随机字节做指纹、或需要自行续期写回凭据的插件不必再因宿主缺方法失败。

> `login.interaction.v1` 已接通：账号对话框里的「插件登录」会走 `PluginLoginFlow`（宿主生成流程标识 → 插件返回授权地址与轮询间隔 → 系统浏览器授权 → 轮询取回凭据写入账号）。

> **修正**：上面「可以聊天」的说法对 `catpaw` 不成立。`catpaw` 的聊天依赖 `http.catpaw-turn.v1`，桌面端这一能力由宿主内置的 `wasm/catpaw_turn` 引擎提供（33 个文件约 5600 行 Rust：会话注册表、worker、SSE 转写、工具证据、输出视图、结算与清理），并不是插件自己能完成的一次普通 `chat` 调用。安卓端目前只把它作为能力占位放行，实际发起对话会得到明确的「原生辅助能力不可用」提示。要真正支持，需要把该回合引擎移植成 Kotlin 的对应实现，属于独立工程，不能靠补一个钩子解决。

> `login.sms.v1` 已接通（**实验性**）：「短信验证码登录（实验）」入口把 `login.sms.send` / `login.sms.verify` 转给插件的 `admin.action`，宿主只做手机号/验证码表单与账号落库；手机号校验、重发冷却、票据与人机验证 challenge 都由插件自己负责。目前没有真实手机号可测，只验证了插件侧对 `admin.action` 的应答形状（`autoclaw` 的 `login.start` 会明确回「请使用手机验证码登录」，说明短信通道才是它的预期入口）。

> `login.managed.v1` / `login.loopback.v1` 已由宿主自己实现：回环监听、`oauthState` 校验、回调分类（成功 / 拒绝 / 无回调但一次授权码、无回调但多条授权码 / 选择项）、托管上下文透传（`flowId`、`providerLoginStartUrl`、`tokenEndpoint`、`callbackPath`、`callbackUrls`、`redirectUri`、`creativeUrl`、`webOrigin`、`oauthState`、`oauthStateRequired`），以及插件发布的声明式步骤（`Message` / `Next` / `Done`）与一次性凭证消费。桌面端给托管登录配的 **Provider 私有原生 helper**（`login.trae.*`、`login.kiro.exchange`、`login.autoclaw.authorization`）仍无安卓实现：随插件能力协商走通用流程的家（`kiro` 的门户 + AWS 授权、`autoclaw`、`loomy`）可用，`trae` 一旦走到私有 exchange 仍会失败。

> `credential.kiro-external-refresh.v1` 已实现（`KiroExternalRefresh`）：插件可对自己账号的 `external-idp` 凭据发起「外部 IdP 续期」。宿主校验端点（必须 https、443、带点域名、非 IP、无 userinfo/query/fragment），以 `grant_type=refresh_token` 表单请求且**不跟随重定向**，响应限 128 KiB；用「端点 + refresh」的 SHA-256 stamp 一次性预占（未确认前不重复消费原凭据），成功后把 `accessToken` / `refreshToken` / `expiresAt` 交回插件。

> `login.codearts.v1` / `http.codearts-session.v1` 已实现（`CodeArtsLogin`、`CodeArtsSession`）：宿主在 `127.0.0.1` 上起一次性回环接收华为云授权回调（只接受 `/oauth/callback`、拒绝外来端口/host/scheme 与重复参数），用 PKCE + DPoP（ES256）把授权码换成 STS 临时凭据并向 `caller-identity` 查身份；无回调时按插件给的 ticket 走临时登录兜底（约一小时到期）。会话心跳按账号身份限三路并发、每 30 秒 `busy`，结束发一次 `idle`。

> `login.captcha.geetest.v1` / `login.captcha.alicom4.v1` / `login.captcha.aliyun.v1` 已实现（`LoginCaptcha`、`LoginInteractions`）：交互式登录声明了人机验证时，账号对话框内嵌 WebView 渲染第三方组件（极验 `gt.js`、阿里云 `ct4.js`、`AliyunCaptcha.js`，由官方 CDN 加载，需联网），结果经 JS 桥回传；宿主按桌面 `plugin_host/wasm/login.rs` 同一套规则校验声明与提交（步骤归属、必填/选项、验证码结果结构），提交按钮在验证完成前禁用。验证码组件加载失败会提示重试。

> `login.sms.alicom4.v1` 已实现（`PluginSmsLogin`）：短信链路里插件回 `status=captcha` 时，宿主解析 `challenge`（`alicom4` / `aliyun` / `geetest`），校验插件声明的能力（`alicom4` 需 `login.sms.alicom4.v1` 或 `login.captcha.alicom4.v1`，`aliyun` 需 `login.captcha.aliyun.v1`），在短信表单内嵌 WebView 完成验证，结果随 `login.sms.send` / `verify` 的 `captcha` 参数交给插件；外部验证链接回包明确报「暂不支持」。

> `resources.cookie-file.v1` 已实现（`CookieDatabase`，只对 `kuku` 开放）：用户在「账号 → 添加账号 → 库库」里用系统文件选择器挑出库库客户端的 Cookie 数据库（`.db`），宿主只读地解析（base64 解码 → 校验 `SQLite format 3\0` 头与 32 MiB 上限 → 临时文件只读 SQLite 查询），把 BDUSS 系明文 Cookie 一次性交给插件；域名必须落在 `baidu.com`、同名 Cookie 值必须一致、超过 128 条或含不可打印字符都会拒绝。客户端新版本把 Cookie 改为加密存储时，宿主会明确提示改用网页登录或粘贴 Cookie，不会静默失败。

> `protocol.convert.v1` 已实现（`WasmProtocolConverters`）：zcode / zcode-intl 的套餐池通道会把 chat 请求转成 Anthropic Messages 请求、再把 Anthropic SSE 转回 chat SSE。宿主用网关现有的 `AnthropicUpstream.requestBody` 与 `StreamDecoder` + `ChatStreamEncoder` 完成转换：`protocol.request` 转请求体（模型取插件传入的 wire model）、`protocol.open` / `push` / `close` 维护单次调用内的流句柄（输入分片 base64 ≤64 KiB、结果 ≤4 MiB、收尾必须空数据），上游 `event: error` 会转成 `proxy_error` 帧并以 `[DONE]` 收尾。当前仅支持 `anthropic → chat` 方向，其它协议返回 `unsupported`。

> `verification.account.v1` / `verification.claim.v1` 已实现（`WasmVerificationLeases` + `PluginModelCaptcha` + `PluginZcodeClaim`）：插件用 `verification.lease.open`（`ttlMs`，上限 50 秒）、`check`（`requestId`）与 `close` 登记领取/实名验证租约，宿主只在单次插件调用内跟踪租约过期与关闭状态。安卓端没有桌面端那套 `/api/zcode/captcha` 管理接口和领取验证审核通道，改为在「账号」页给声明对应能力的插件账号（`zcode` / `zcode-intl`）提供两个入口：「验证码」（`ModelCaptchaDialog` → `PluginModelCaptcha`）读取 `captcha.stats` 展示验证码池，必要时联网 `claim.captcha-config` 获取官方阿里云滑块配置，滑块通过后 `captcha.push` 提交令牌，并可 `captcha.cancel` 清空；「领取」（`ClaimPlanDialog` → `PluginZcodeClaim`）用 `claim.preview` 列出每日签到套餐与领取状态，点「领取」后带当前账号的 `provider/accountId/configId` 绑定与验证码结果调用 `claim.claim`，`already_claimed` 视为此前已领取。插件侧手动领取走 `verification::supplied` 同步校验分支，因此桌面端的自动领取 / 等待式「领取验证」（`claim.verification.poll` / `claim.verification.complete` 常驻验证码池轮询）未移植。

| 提供商 | 缺失能力数 | 缺少的能力 |
| --- | --- | --- |
| `accio` | 0 | 可用 |
| `accio-cn` | 0 | 可用 |
| `atomcode` | 0 | 可用 |
| `autoclaw` | 0 | 可用（短信验证码登录，实验性） |
| `autoclaw-intl` | 0 | 可用（阿里云滑块人机验证） |
| `astudio` | 0 | 可用（极验人机验证） |
| `catpaw` | 1 | http.catpaw-turn.v1 |
| `cline-free` | 0 | 可加载（本机登录态导入不可用） |
| `commandcode` | 0 | 可加载（本机登录态导入不可用） |
| `dumate` | 0 | 可加载（本机登录态导入不可用） |
| `kiro` | 0 | 可用（门户 + AWS 授权、外部 IdP 续期） |
| `kuku` | 0 | 可用（导入库库客户端 Cookie 库） |
| `lobsterai` | 0 | 可用 |
| `loomy` | 0 | 可用（短信验证码登录，实验性） |
| `modelscope` | 0 | 可用 |
| `modelscope-intl` | 0 | 可用 |
| `officeace` | 0 | 可用 |
| `qoder` | 0 | 可加载（本机登录态导入不可用） |
| `qoder-intl` | 0 | 可加载（本机登录态导入不可用） |
| `quwork` | 0 | 可加载（本机登录态导入不可用） |
| `qwenwork` | 0 | 可加载（本机登录态导入不可用） |
| `qwenwork-intl` | 0 | 可加载（本机登录态导入不可用） |
| `raccoon` | 0 | 可加载（本机登录态导入不可用） |
| `trae` | 0 | 可加载（插件登录需要桌面私有 `login.trae.*`，安卓未移植） |
| `workbuddy` | 0 | 可加载（本机登录态导入不可用） |
| `workbuddy-intl` | 0 | 可加载（本机登录态导入不可用） |
| `antigravity` | 1 | antigravity.acp.v1 |
| `codearts` | 0 | 可用（华为云授权登录 + 会话心跳） |
| `doubaowork` | 2 | claim.doubao-tasks.v1<br>http.doubao-turn.v1 |
| `monkeycode` | 0 | 可用（MonkeyCode 计算验证；托管任务仅放行协商） |
| `monkeycode-intl` | 0 | 可用（MonkeyCode 计算验证；托管任务仅放行协商） |
| `zcode` | 0 | 可用（套餐池通道：协议转换 + 领取验证租约；账号页「领取」手动领套餐） |
| `zcode-intl` | 0 | 可用（套餐池通道：协议转换 + 领取验证租约；账号页「领取」手动领套餐） |
| `codar` | 0 | 可用（短信验证码登录 + alicom4 人机验证） |

## 桌面端专属能力（安卓无法真实提供）

- `native.helpers.v1` / `desktop.credentials.v1`：读取桌面客户端本地凭证与系统钥匙串。
- `desktop.launch.v1`：拉起桌面程序。
- `http.*-turn.v1` / `claim.*`：依赖主程序模拟客户端私有接口、私有加密或验证码换券（`crypto.monkeycode-cap.v1`、`protocol.convert.v1`、`verification.*` 已实现，不再在此列）。
- `antigravity.acp.v1`：依赖本机 `agy` CLI 的 ACP。

## 后续可补齐的宿主能力

1. `http.managed-task.v1` / `claim.*`：提供商专属接口（`crypto.monkeycode-cap.v1`、`protocol.convert.v1`、`verification.*` 已补齐）。
2. `http.catpaw-turn.v1`：需要把桌面端的 catpaw 回合引擎（约 5600 行 Rust）移植为 Kotlin。

## 插件登录怎么用

「账号 → 添加账号」里选中插件提供的 Provider 后，点 **插件登录**：

- 插件只给了授权地址（`login.forms.v1` 的网页授权）→ 用系统浏览器打开，宿主按插件给的间隔 `login.poll`，授权完成后自动落库。
- 插件给了声明式步骤（`login.interaction.v1` 的 `fields`）→ 宿主直接渲染成表单（`type: password` 用密码框），提交走 `login.submit`；插件返回下一步会继续刷新表单，直到 `Done`/`Failed`。
- 步骤声明了人机验证（`login.captcha.*` 的 `captcha`）→ 表单下方内嵌 WebView 完成极验/阿里云滑块/alicom4 验证，验证通过前提交按钮禁用；结果一次性随 `login.submit` 提交，宿主校验后才转给插件。
- 插件走托管回环（`login.managed.v1` / `login.loopback.v1`）→ 宿主起 `127.0.0.1` 监听，把 `flowId`、回调地址、`oauthState` 交给插件，系统浏览器授权后自动捕获回调。`kiro` 的门户授权返回多个登录方式时会先在对话框里选择，再进入下一段（AWS IdP）授权。
- 插件报错（缺少桌面能力、上游拒绝等）时原文显示在对话框中，不会被吞掉；也可以到「插件 → 能力」逐项看所缺能力，或用「自检」确认握手是否通过。

`kuku` 另有一个 **导入库库客户端 Cookie 库（.db）** 入口：在库库官方客户端登录后，把它的 Cookie 数据库交给系统文件选择器选中，宿主解析出 BDUSS 系明文 Cookie 后交给插件归一化并落库，不需要浏览器。

声明了 `login.sms.v1` 的 Provider（目前 `autoclaw`、`loomy`、`codar`）还会多出 **短信验证码登录（实验）** 入口：填国家码与手机号 → 发送验证码 →（插件要求时）完成人机验证 → 填验证码登录，成功后账号自动落库。

凭据落库后，后续对话请求由插件自己读取 `credentials`，与内置 Provider 行为一致；`external-idp` 凭据的续期由宿主的 `credential.kiro-external-refresh.v1` 代劳。

## 其余 3 家：逐家缺口

| Provider | 缺少的能力 | 声明的桌面 helper | 托管登录 profile |
| --- | --- | --- | --- |
| `antigravity` | `antigravity.acp.v1` | — | — |
| `catpaw` | `http.catpaw-turn.v1` | `desktop.credentials.catpaw.v1` | `catpaw.passport.v1` |
| `doubaowork` | `claim.doubao-tasks.v1`<br>`http.doubao-turn.v1` | `desktop.credentials.doubaowork.v1` | — |

结论（按可移植性排序）：

1. **依赖本地程序**：`antigravity` 依赖本机 `agy` CLI 的 ACP。
2. **依赖私有协议或私有加密**：`doubaowork`（验证码换券）；`catpaw` 需要移植整套回合引擎。

这几类都不是「补一个通用宿主方法」能解决的；安卓端要么逐家移植主程序逻辑（每家几百到上千行 Rust ↔ Kotlin），要么在「账号」页用 OpenAI 兼容配置接入同类上游。当前剧本：**31 家开箱即用（含 kiro 双段授权与外部续期、codearts 华为云授权、kuku 客户端 Cookie 库导入、astudio / autoclaw-intl / codar 人机验证登录、monkeycode 计算验证、zcode 套餐池通道）+ 若干短信/表单登录 + 其余按上表原因明确标注**。

## 插件安装入口

插件页提供四条路径：粘贴 zip 地址、选择本地 zip、「官方发布」和「检查更新」。后两者读取 [`Agent2Builder/agent2api-providers-releases`](https://github.com/Agent2Builder/agent2api-providers-releases) 的最近发布，把 `agent2api-wasm-<providerId>-<version>-wasm32-unknown-unknown.zip` 解析成每个提供商可下载的最新版本；点「下载」复用 `PluginManager.installFromUrl`，与手动粘贴地址完全同一条链路。「检查更新」把已安装插件的清单版本与发布版本按语义化版本比较，可更新的插件卡片上会出现「更新 vX」按钮，更新同样是重新安装同一个包（覆盖 `files/plugins/<packId>` 并重新加载）。解析、取最新与版本比较的逻辑在 `PluginReleaseCatalog`（`isNewer`），有单测覆盖。
