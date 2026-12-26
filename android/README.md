# Agent2API for Android

把桌面端 Agent2API 的**网关内核**搬到 Android：本机跑一个 OpenAI 兼容的 HTTP 网关，
用多账号轮转把请求转发到上游，并提供账号 / 模型映射 / 网关 Key / 日志 / 设置的手机界面。

> 只复用协议与路由语义，**不复用**桌面端的 WASM 插件宿主与桌面 UI（在 Android 上不可用），
> 插件的能力用原生等价物替代：Provider 插件 → 多个上游配置，用量采集插件 → 云端统计上报。

## 模块

| 模块 | 说明 |
| --- | --- |
| `gateway-core` | 纯 Kotlin/JVM：错误协议、模型目录与路由、SSE 编码、协议转换（无 Android 依赖） |
| `provider-api` | 上游适配契约（`ProviderAdapter` / `ProviderConfig` / `ProviderChunk`…，对应桌面端的 Provider 插件接口） |
| `provider-openai-compat` | OpenAI 兼容上游实现（Chat Completions、SSE、错误分类、冷却判定），每个上游配置一个实例 |
| `gateway-http` | Ktor 服务端（CIO）：`/v1/chat/completions`、`/v1/models`、`/v1/messages`、`/v1/count_tokens`、`/v1/responses`、CORS、鉴权 |
| `data` | Room 持久化（账号 / 网关 Key / Provider 配置 / 模型映射 / 请求日志 / 统计 / 设置）+ Keystore AES-GCM 加密 |
| `service` | 前台服务（`specialUse`）：装配依赖、启停 Ktor、通知与停止按钮、WakeLock / WifiLock、开机自启、云端统计上报循环 |
| `work` | WorkManager 日维护：日志清理、网关 Key 到期提醒 |
| `ui` | Compose Material3 界面（网关 / 账号与上游 / 模型 / 密钥 / 日志 / 设置） |
| `app` | 壳工程：Application、MainActivity、清单合并 |

## 构建

需要 JDK 17 与 Android SDK（compileSdk 35，minSdk 26 / targetSdk 35）。仓库内未提交 `local.properties`，
用环境变量指定 SDK；Gradle Wrapper 已一并提交，首次执行会自动下载 Gradle 8.11.1：

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-17.0.4'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
.\gradlew.bat :app:assembleDebug          # macOS / Linux: ./gradlew :app:assembleDebug
```

产物：`android/app/build/outputs/apk/debug/app-debug.apk`。

首次构建需要联网拉取依赖（Compose / Ktor / Room / JUnit 等）。
Gradle 8.11.1、AGP 8.7.3、Kotlin 2.1.0 均已通过编译与打包验证。

## 测试

```powershell
.\gradlew.bat :gateway-core:test :gateway-http:test :provider-openai-compat:test
.\gradlew.bat :service:testDebugUnitTest
```

共 60 例，全部通过：

- 网关核心 18 例：协议转换金标准（Responses/Anthropic → Chat、工具调用、count_tokens 估算）、错误协议形状、选路排序、冷却按上游真名隔离、冷却上限与过期、模型解析与 Key 名单；
- 网关 HTTP 表面 9 例：鉴权、CORS、SSE、Anthropic 视图、count_tokens、404/501；
- 转发流水线 10 例：429 冷却换号、401 刷新重试、致命错误直通、内容拦截不重试、全冷却 429、流式分块、客户端断开取消、缺少 model 补写、按模型绑定选 Provider；
- 真端口冒烟 2 例：CIO 实际绑定随机端口，走真实 TCP 验证 `/health`、匿名列表、401、非流式、SSE、`/v1/messages`、count_tokens 与 `/v1/responses`（含 SSE 事件序列）；
- OpenAI provider 15 例：URL 归一、请求改写、SSE 增量、错误分类、`[DONE]`、重试改写等；
- service 6 例：多 Provider 注册表（按配置创建 / 复用 / 未知 id / 空 id）与云端上报正文口径。

## 使用

1. 打开 App →「网关」→「启动」，首次会请求通知权限；前台通知常驻，可一键停止。
2. 「账号」页先建**上游配置**（Id、显示名、Base URL、可选 Organization，默认一个 `openai` 配置指向
   `https://api.openai.com/v1`），再给每个上游加账号 API Key。
3. 「模型」建对外模型名 → 上游模型名的映射，绑定到某个上游配置，并设置默认模型。
   转发时按绑定的配置取账号，账号间按优先级轮转，429/401 会按源端语义冷却或刷新重试。
4. 「密钥」创建网关 API Key（只在创建时展示一次，可限模型名单与有效期）。
5. 客户端把 Base URL 指向 `http://127.0.0.1:<端口>/v1`，API Key 填上一步的值；
   需要手机与电脑同网时，在「设置」打开「允许局域网访问」，用 `http://<手机IP>:<端口>/v1`。
6. 「设置 → 云端统计」填上报地址（可选 Token 与间隔），网关启动期间按间隔 POST 每日请求量与 token 汇总；
   「立即上报」可手动触发，结果显示在按钮下方。

默认端口 3065（与桌面端一致），监听 `127.0.0.1`；日志保留天数与 SSE 心跳（默认 15 秒）在「设置」里改。

## 与桌面端的差异

- **WASM 宿主不移植，能力用原生实现替代**：
  - Provider 插件 → 「账号」页的多个上游配置，每个配置是一个 `OpenAiCompatProvider` 实例，
    支持任意数量的 OpenAI 兼容上游；模型映射绑定到具体配置，转发时只走该配置下的账号。
    自定义非 OpenAI 协议的上游仍需改代码（新增 `ProviderAdapter` 实现并注册）。
  - 用量采集插件 → 「设置 → 云端统计」，按固定 JSON 口径主动 POST 到用户配置的地址。
  - 定时任务插件 → 内置的 WorkManager 日维护（日志清理、网关 Key 到期提醒）与前台服务自启。
- **`/v1/responses` 为单向 HTTP 实现**：源端是 WebSocket 双向协议（用于 Responses 原生会话），
  Android 按无状态 HTTP 语义实现——请求态转 Chat 转发，响应侧产出 `response` 对象
  （`output_text` / `output`）或完整 SSE 事件序列（`response.created` → `output_text.delta` → `completed`），
  并支持 `/v1/responses/count_tokens`。不支持的字段（`previous_response_id`、`store` 等）按无状态处理。
- **统计口径**：本地 Room 记录请求量 / 成功率 / token 汇总，云端上报只发每日聚合，不发请求明细。
- **进程内运行**：网关与界面同进程；系统回收后依赖 START_STICKY 与开机自启恢复，不做独立子进程。
- **设备侧验证范围**：已在 Android 模拟器（Android 9，雷电）上跑通安装、密钥/账号创建、前台服务启动，
  以及 `adb forward` 后的 `/health`、匿名 `/v1/models`、带 Key 的鉴权通过路径与无 Key 的 401；
  Doze、厂商后台限制、长时间 SSE 长连接等场景仍需在更多真机上回归。

## 许可证

本目录代码随仓库根 [LICENSE](../LICENSE) 以 **AGPL-3.0** 授权。
