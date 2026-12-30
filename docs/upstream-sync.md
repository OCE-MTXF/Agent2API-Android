# 上游同步状态（v3.7.6）

本文记录 Android 基线相对上游 Agent2API **v3.7.6** 的对齐状态。它回答一个问题：上游已经有的东西，在 Android 上到底处于哪一步。

> ⚠️ **本表是 2026-12-27 19:10 +08:00 的历史快照，已有部分结论过时**（例如文中「无 PowSolver / 无 VisionCompat / 无 RouteSticky 源码」等条目：这些纯模块/实现此后已落地并有单测，但仍大多**未接入生产运行路径**）。以当前源码与 PR #3 正文的「验证 / 已知限制」为准；此表仅保留作 12-27 时点的盘点记录，未逐行重写。
> 快照时间：**2026-12-27 19:10 +08:00**。工作树仍在被多个会话并发修改；本表按该时刻磁盘内容与已合并报告标注，之后落地的切片需在合并时自行更新本表。
> 依据：`android/.scratch/team/repos/upstream/Agent2API-3.7.6`（commit `da471ecf86ad15583514fb209b19762161e138e3`），以及 `android/.scratch/team/reports/` 下的切片报告。
> 这不是路线图，只陈述事实状态；「未接入」不等于「会被接入」。

## 状态图例

| 标记 | 含义 |
|---|---|
| ✅ 已完成 | 代码已合入、测试通过，并且已接入实际运行路径（有生产调用点） |
| 🟢 已上线（壳） | HTTP 壳/端点代码已落地，但尚未注册进 `GatewayModule` 路由或未装配数据源，外部请求暂走 404/403 兜底 |
| 🟡 纯逻辑已交付，未接入 | 纯 Kotlin 模块 + 单测已交付，但生产调用点/端点/UI 尚未接上 |
| ⏳ 进行中 | 有活跃 claim/报告，尚未交付到本表快照时刻 |
| ❌ 缺失 | 上游有、Android 无对应实现或迁移决定 |
| 🖥️ 桌面专属 | 上游实现依赖桌面端（本地管理面/Web UI/桌面后端），Android 无对应形态或明确不移植 |

## 1. 核心网关与协议

| 上游 v3.7.6 面 | Android 状态 | 证据 / 备注 |
|---|---|---|
| OpenAI Chat/Completions、Anthropic Messages、Responses（HTTP + WS）、Decisions、Gemini、Ollama、Embeddings、Rerank、Count Tokens | ✅ | `gateway-http/.../GatewayModule.kt` 路由；README 协议表与实现一致 |
| 图像生成/编辑/文件、语音 recognition/speech、TTS 透传 `tts`、Gemini TTS `gemini_tts` | ✅ | `provider-openai-compat/.../GeminiSpeech.kt`、`OpenAiCompatProvider.kt:401-493`、`gateway-http/.../AudioEndpoints.kt`；provider 模块 68 tests 绿（`reports/tts-gemini.md`） |
| Claude Desktop 3p 模型直链 | ✅ | `gateway-http/.../ModelEndpoints.kt` + `claude-desktop` 路由 |
| `stop` 形状归一（`core/upstream/stop_normalize.rs`） | ✅ | `gateway-core/.../StopNormalize.kt`，生产调用点 `OpenAiCompatProvider.kt:111`；`reports/stop-normalize.md` |
| 账号错误语义（`core/account_error_semantics.rs`） | ✅ | `gateway-core/.../AccountErrorSemantics.kt`，WASM→网关 `accountSemantic` 增量传导（`GatewayPipeline.kt:124-131`、`PassthroughForwarder.kt:101-108`）；`reports/account-error-semantics.md` |
| Tool schema `$ref/$defs/definitions` deref（`core/protocol/tool_schema.rs`） | 🟡 | `gateway-core/.../ToolSchemaDeref.kt` 纯实现 + 10 tests；生产调用点未接（`OpenAiCompatProvider.kt` 无引用），接入决策因属于 Android 定制 provider 偏差而待定；`reports/tool-schema-deref.md` |
| `protocol.request` 通道感知上限（channelLimit − 11 信封字节，413 `plugin_request_too_large`） | ✅ | `service/.../WasmProtocolConverters.kt:45-171` 支持 `channelLimit`；宿主调用点 `WasmPluginHost.kt:44,50-51,357` 传入 `plugin.messageLimit`；`reports/protocol-request-limit.md` |
| 插件 `hostContract()` 诚实上限（16 MiB 通道 + protocol 限额） | ✅ | `provider-wasm/.../WasmSpec.kt:742-776`（能力集 `HOST_CAPABILITIES` 在 `:667`）；`reports/protocol-request-limit.md` |
| 推理强度/思考规则（reasoning rules） | 🟡/⏳ | `gateway-core/.../ReasoningRules.kt` 已存在，`ProtocolTranslator.kt` 仅 1 处引用；完整接线状态未在快照时验证，属 706 团队切片（`reports/reasoning-rules.md`） |
| 上游请求预算/限制（`protocol/request_limit.rs`） | 🟡/⏳ | 报告存在（`reports/protocol-request-limit.md` 为通道上限切片）；budget 合并状态未验证 |
| Responses native `responses_start`（上游 native 工具） | ❌ | 无对应实现；Android 的 Responses 走 HTTP/WS 代理（`ResponsesUpstream.kt`、`ResponsesWebSocket.kt`） |
| 视觉兼容层（`core/vision_compat/*`） | ❌/⏳ | 无 `VisionCompat` 源码（grep NONE）；图像选择/转码是 Android 自有（见 §4） |
| Provider loop 预算/路由粘滞/错误规则/安全护栏（`provider_loop/*`、`route_sticky`、`safeguards`） | ❌ | 无 `RouteSticky`/`ProviderLoopBudget`/`Safeguards`/`ErrorRules` 源码（grep NONE）；`provider-loop-triage.md` 仅审计 |

## 2. 管理面 HTTP（上游 desktop-tauri 的 `/api/*`）

上游管理面是桌面端内嵌服务；Android 没有等价管理面 HTTP 服务，多数端点没有迁移载体。已开始落地的只做「网关侧只读/受限」子集：

| 上游端点 | Android 状态 | 证据 / 备注 |
|---|---|---|
| `GET /v1/quota`（默认关闭，403 `quota_api_disabled`） | 🟢 | `gateway-http/.../QuotaEndpoints.kt` 壳已实现；**未在 `GatewayModule.kt` 注册**（19:10 时无引用），`Route.quotaRoutes` 待 gateway-wire 接入；service 侧 `QuotaSnapshotSource` 装配未完成 → 当前 `/v1/quota` 仍走 404 兜底 |
| `GET /api/vouchers/active`、`POST /api/vouchers/claim` | 🟢 | `gateway-http/.../VoucherRuntimeEndpoints.kt:34,37` 壳已实现；未注册进 `GatewayModule`；无 Android UI（`ui/` 无 Voucher 屏幕） |
| 签到中心（`/api/checkin/*` 计划/批量/信用） | ❌ | 无 `CheckinEndpoints`/`checkin.routes`（grep NONE）；纯逻辑 `CheckinBatchControl.kt`/`CheckinCampaign.kt` 已交付但未接入（见 §3） |
| `GET /api/settings/bootstrap` | ❌ | 未实现 |
| 导出 zip（`/api/export/zip`） | ❌ | 未实现 |
| 模型状态批量/自动启用、模型指纹记录（`/api/models/state` 等） | ❌ | 未实现 |
| 路由/模型管理、粘滞路由管理 | ❌ | 未实现 |
| 安全护栏/调试/可观测管理面 | ❌ | 未实现 |

说明：`QuotaEndpoints.kt:41-45` 明确 Android 无管理面，`quotaApiEnabled` 由调用方注入；未装配时按「功能不可用」回 403，绝不伪造空 200。

## 3. 插件 ABI、能力与账号

| 上游面 | Android 状态 | 证据 / 备注 |
|---|---|---|
| 插件 ABI v3.7.6 宿主能力集 | ✅（47 项） | `provider-wasm/.../WasmSpec.kt:54-126` `HOST_CAPABILITIES` 47 项；`docs/plugin-support.md` 的能力列表只列了 45 项（漏 `crypto.monkeycode-cap.v1`、`http.managed-task.v1`）——文档漂移，非代码缺陷 |
| 插件完整性（34 个插件包） | 31 完整 / 3 缺能力 | `android/.scratch/manifests`；缺：antigravity(`antigravity.acp.v1`)、catpaw(`http.catpaw-turn.v1`)、doubaowork(`claim.doubao-tasks.v1`+`http.doubao-turn.v1`) |
| 登录流：OAuth/PKCE、设备码、短信登录、CRS 多轮、Kiro 两阶段 + external refresh、CodeArts、MonkeyCode cap、声明式 credentials（`login.interactions`） | ✅ 多数 / 🟡 部分 | `service/.../plugin/`：`KiroLogin.kt`、`KiroExternalRefresh.kt`、`CodeArtsLogin.kt`、`CodeArtsSession.kt`、`PluginSmsLogin.kt`、`PluginLoginFlow.kt`、`LoginInteractions.kt`、`DeclarativeCredentials.kt`（纯，仅自身引用，未确认宿主接线） |
| `native.call` 工具辅助（crypto.pbkdf2/gzip/sqlite 等） | ❌ | `WasmPluginHost.kt:283-297` 明确 `native_helper_unavailable`；README 已声明 |
| `crypto.pow`（SHA-256 PoW / hashcash） | ❌ | 无 `PowSolver` 源码（grep NONE）；上游 ABI 项在能力表中声明但无实现 |
| `claim.verification.*` / `claim.plan` | ✅ | `PluginZcodeClaim.kt`、`ClaimPlanDialog.kt`、`WasmSpec.kt` 能力声明 |
| `http.managed-task.v1`（托管 HTTP 任务） | ✅ | 在 `HOST_CAPABILITIES` 中；宿主 `http.serveStream` 支持（`WasmPluginHost.kt`） |
| 插件包发布/目录（`plugin-release-catalog`） | ✅ | `service/.../plugin/PluginReleaseCatalog.kt` |
| 签到批处理控制（`core/billing/checkin/batch.rs`） | 🟡 | `gateway-core/.../CheckinBatchControl.kt`（476 行，732 行测试，绿）+ `CheckinCampaign.kt`；无端点/调度器/UI 接线（`reports/checkin-batch-control.md` 明示纯切片） |
| 签到计划模型（`CheckinSchedules` 等） | 🟡 | `CheckinCampaign.kt` 存在，未见调用点 |
| 合作福利/Voucher 纯逻辑（`core/billing/vouchers.rs` 等） | 🟡 | `gateway-core/.../Vouchers.kt`（64 处内部引用），无端点/UI 接线 |
| 密钥作用域（`core/api_keys/key_scope.rs`） | 🟡 | `gateway-core/.../KeyScopePolicy.kt` 纯模块；仅 `Models.kt` 1 处引用，未见请求路径强制 |
| 账号错误语义 × 插件 HTTP 控制错误（`wasm/errors.rs`） | 🟡 | `provider-wasm/.../ProviderHttpControlError.kt` 纯模块，仅自身引用（未接入 Envelope/WasmPluginHost） |

## 4. Android 专属、上游没有或形态不同

| 面 | 状态 | 说明 |
|---|---|---|
| 图片自动选模型 + 尺寸校验 + Java 解码转码 | ✅ Android 自有 | `gateway-http/.../ImageModelSelection.kt`、`ImageInput.kt`、`service/.../AndroidImageTranscoder.kt`；上游无等价（桌面用 image crate 解码） |
| 前台服务/通知/开机广播/WorkManager 日志维护 | ✅ Android 自有 | `service/.../GatewayForegroundService.kt`、`GatewayNotifications.kt`、`GatewayBootReceiver.kt`、`work/.../LogMaintenanceWorker.kt` |
| Jetpack Compose 管理 UI（账号/密钥/模型/插件/设置/日志/面板/请求热图） | ✅ Android 自有 | `ui/src/main/kotlin/com/agent2api/ui/**`；无插件市场/福利/签到中心屏幕 |
| Keystore/SecretBox 密钥存储、Room 数据库 | ✅ Android 自有 | `data/.../SecretBox.kt`、`AppDatabase.kt` |

## 5. 桌面专属，明确未移植（不是「缺 TODO」）

以下上游能力依赖桌面环境或桌面管理面，Android 当前没有对应形态，**不应在功能宣传中暗示已支持**：

- 桌面 Web 管理前端（`desktop-ui/*`）、桌面设置/路由/模型管理页；
- 桌面凭据存储后端（macOS Keychain / Windows Credential Manager / Linux Secret Service）；
- 桌面浏览器 profile / 系统代理 / 防火墙辅助；
- 桌面签到计划与批量签到调度器、福利中心 UI（Android 仅有纯逻辑与 HTTP 壳，未接 UI/调度）；
- 桌面插件市场 UI、桌面日志导出 zip、桌面 native helper 的完整工具集；
- 桌面端「账号导入/导出、设置导入/导出」的 UI 形态（部分逻辑可由 Android 自建，但当前未做）。

## 6. 未接入/未发布清单（快照时刻）

- **routes 未注册**：`/v1/quota`、`/api/vouchers/active`、`/api/vouchers/claim`（壳在，`GatewayModule.kt` 未挂）。
- **纯逻辑未接生产**：`ToolSchemaDeref`、`CheckinBatchControl`/`CheckinCampaign`、`Vouchers`、`KeyScopePolicy`、`ReasoningRules`（部分）、`ProviderHttpControlError`、`DeclarativeCredentials`。
- **完全缺失**：checkin 管理端点、bootstrap、export zip、模型状态批量/指纹、路由/粘滞管理、safeguards/可观测管理、`native.call`、`crypto.pow`、vision_compat、provider_loop 预算。

修改本文件时请保留「未接入/未发布」标记，直到对应切片有生产调用点并在报告中给出验证。
