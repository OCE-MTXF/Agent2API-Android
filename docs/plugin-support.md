# WASM 提供商插件在安卓端的支持矩阵

安卓版与桌面端共用同一套提供商 WASM 插件（`agent2api-wasm-<id>`，ABI 版本 1）。宿主的 manifest 能力（`requires`）决定插件能否启动；缺失能力会在插件页红色列出并禁止自检。

当前 **7 / 34** 家可用：`accio-cn`、`accio`、`atomcode`、`lobsterai`、`modelscope-intl`、`modelscope`、`officeace`。

宿主已声明的能力（29）：http.v1、http.timeout.v1、accounts.cas.v1、accounts.identity.v1、clock.v1、random.v1、catalog.v1、catalog.accounts.v1、errors.v1、state.v1、settings.v1、settings.schema.v1、chat.stream.v1、resources.v1、runtime.architecture.v1、login.forms.v1、login.interaction.v1、login.callback.v1、request.context.v1、runtime.platform.v1、locks.v1、sessions.v1、runtime.client-fingerprint.v1、resources.fetch-public.v1、http.account-origin.v1、checkin.rolling.v1、tasks.v1、images.v1、protocol.convert.v1。

> `checkin.rolling.v1`、`tasks.v1`、`images.v1`、`protocol.convert.v1` 属于宿主承担契约的能力：安卓端没有签到、任务、生图入口，协议转换由宿主自己的编码器完成，插件不会在这些路径上被调用。对纯聊天场景是安全的，但不等于完整实现。

> `login.interaction.v1` 已接通：账号对话框里的「网页登录（插件）」会走 `PluginLoginFlow`（宿主生成流程标识 → 插件返回授权地址与轮询间隔 → 系统浏览器授权 → 轮询取回凭据写入账号）。

| 提供商 | 缺失能力数 | 缺少的能力 |
| --- | --- | --- |
| `accio` | 0 | **可用** |
| `accio-cn` | 0 | **可用** |
| `atomcode` | 0 | **可用** |
| `lobsterai` | 0 | **可用** |
| `modelscope` | 0 | **可用** |
| `modelscope-intl` | 0 | **可用** |
| `officeace` | 0 | **可用** |
| `qoder` | 1 | native.helpers.v1 |
| `qoder-intl` | 1 | native.helpers.v1 |
| `qwenwork` | 1 | native.helpers.v1 |
| `qwenwork-intl` | 1 | native.helpers.v1 |
| `antigravity` | 2 | antigravity.acp.v1<br>desktop.launch.v1 |
| `cline-free` | 2 | native.helpers.v1<br>desktop.credentials.v1 |
| `codearts` | 2 | http.codearts-session.v1<br>login.codearts.v1 |
| `commandcode` | 2 | native.helpers.v1<br>desktop.credentials.v1 |
| `dumate` | 2 | native.helpers.v1<br>desktop.credentials.v1 |
| `monkeycode` | 2 | http.managed-task.v1<br>crypto.monkeycode-cap.v1 |
| `monkeycode-intl` | 2 | http.managed-task.v1<br>crypto.monkeycode-cap.v1 |
| `quwork` | 2 | native.helpers.v1<br>desktop.credentials.v1 |
| `raccoon` | 2 | native.helpers.v1<br>desktop.credentials.v1 |
| `trae` | 2 | login.managed.v1<br>login.loopback.v1 |
| `workbuddy` | 2 | native.helpers.v1<br>desktop.credentials.v1 |
| `workbuddy-intl` | 2 | native.helpers.v1<br>desktop.credentials.v1 |
| `autoclaw` | 3 | login.sms.v1<br>native.helpers.v1<br>desktop.credentials.v1 |
| `kuku` | 3 | native.helpers.v1<br>desktop.credentials.v1<br>resources.cookie-file.v1 |
| `loomy` | 3 | login.sms.v1<br>native.helpers.v1<br>desktop.credentials.v1 |
| `zcode` | 3 | verification.account.v1<br>verification.claim.v1<br>desktop.launch.v1 |
| `zcode-intl` | 3 | verification.account.v1<br>verification.claim.v1<br>desktop.launch.v1 |
| `astudio` | 4 | login.sms.v1<br>login.captcha.geetest.v1<br>native.helpers.v1<br>desktop.credentials.v1 |
| `doubaowork` | 4 | claim.doubao-tasks.v1<br>desktop.credentials.v1<br>native.helpers.v1<br>http.doubao-turn.v1 |
| `autoclaw-intl` | 5 | native.helpers.v1<br>desktop.credentials.v1<br>login.managed.v1<br>login.loopback.v1<br>login.captcha.aliyun.v1 |
| `catpaw` | 5 | login.managed.v1<br>login.loopback.v1<br>http.catpaw-turn.v1<br>desktop.credentials.v1<br>native.helpers.v1 |
| `codar` | 5 | login.captcha.alicom4.v1<br>login.sms.v1<br>login.sms.alicom4.v1<br>native.helpers.v1<br>desktop.credentials.v1 |
| `kiro` | 5 | login.managed.v1<br>login.loopback.v1<br>native.helpers.v1<br>desktop.credentials.v1<br>credential.kiro-external-refresh.v1 |

## 桌面端专属能力（安卓无法真实提供）

- `native.helpers.v1` / `desktop.credentials.v1`：读取桌面客户端本地凭证与系统钥匙串。
- `desktop.launch.v1`：拉起桌面程序。
- `login.managed.v1` / `login.loopback.v1`：桌面端受托浏览器登录与本机回调。
- `http.*-turn.v1`：依赖主程序模拟客户端私有接口。

## 后续可补齐的宿主能力

1. `login.sms.v1` / `login.captcha.*`：短信与人机验证（交互式表单已由 `login.interaction.v1` 覆盖）。
2. `http.managed-task.v1` / `http.codearts-session.v1` / `crypto.*`：提供商专属接口。
## 为什么其余 27 家不能直接加载

按 manifest 的 `requires` 统计缺失能力出现次数（34 份 spec）：

- `native.helpers.v1`：20 家 —— 需要主程序用 Rust 实现提供商私有接口（例如 `http.catpaw-turn.v1` 的会话轮换），属于桌面端逻辑，安卓侧没有对应实现。
- `desktop.credentials.v1`：16 家 —— 读取桌面客户端本地凭证库。
- `login.managed.v1` / `login.loopback.v1`：各 4 家 —— 桌面受托浏览器登录与本机回调服务。
- `login.sms.v1`：4 家 —— 桌面代发的短信验证码通道。
- 其余 `desktop.launch.v1` / `verification.*` / `crypto.*` / `http.*-turn.v1` 为单家专属。

这些能力不是「宿主协议」而是「宿主替插件执行提供商私有流程」，桌面端用 Rust 一家家实现；安卓目前只提供通用协议宿主。因此纯聊天路径能覆盖 7 家，其余需要逐家移植主程序逻辑，或者在「账号」页用 OpenAI 兼容配置接入同类上游。
