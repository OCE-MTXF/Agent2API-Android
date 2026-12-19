# WASM 提供商插件在安卓端的支持矩阵

安卓版与桌面端共用同一套提供商 WASM 插件（`agent2api-wasm-<id>`，ABI 版本 1）。宿主的 manifest 能力（`requires`）决定插件能否启动；缺失能力会在插件页红色列出并禁止自检。

当前 **18 / 34** 家可加载，其中 7 家只用宿主通用协议（`accio`、`accio-cn`、`atomcode`、`lobsterai`、`modelscope`、`modelscope-intl`、`officeace`），另 11 家额外声明了桌面端能力，安卓端以「兼容占位」方式放行。

宿主已声明的能力（32）：http.v1、http.timeout.v1、accounts.cas.v1、accounts.identity.v1、clock.v1、random.v1、catalog.v1、catalog.accounts.v1、errors.v1、state.v1、settings.v1、settings.schema.v1、chat.stream.v1、resources.v1、runtime.architecture.v1、login.forms.v1、login.interaction.v1、login.callback.v1、request.context.v1、runtime.platform.v1、locks.v1、sessions.v1、runtime.client-fingerprint.v1、resources.fetch-public.v1、http.account-origin.v1、checkin.rolling.v1、tasks.v1、images.v1、protocol.convert.v1、native.helpers.v1、desktop.credentials.v1、desktop.launch.v1。

> `checkin.rolling.v1`、`tasks.v1`、`images.v1`、`protocol.convert.v1` 属于宿主承担契约的能力：安卓端没有签到、任务、生图入口，协议转换由宿主自己的编码器完成，插件不会在这些路径上被调用。对纯聊天场景是安全的，但不等于完整实现。

> `native.helpers.v1`、`desktop.credentials.v1`、`desktop.launch.v1` 属于**兼容占位**：声明它们只是让插件能通过能力协商启动；一旦插件真的走到「导入桌面本机登录态」「拉起桌面客户端」「原生辅助轮换」这些路径，宿主会返回 `native_helper_unavailable`（账号对话框里提示改用令牌登录或网页登录）。因此这 11 家可以加载、可以用令牌/网页登录、可以聊天，但**不能**从桌面客户端导入现成登录态。

> `login.interaction.v1` 已接通：账号对话框里的「网页登录（插件）」会走 `PluginLoginFlow`（宿主生成流程标识 → 插件返回授权地址与轮询间隔 → 系统浏览器授权 → 轮询取回凭据写入账号）。

| 提供商 | 缺失能力数 | 缺少的能力 |
| --- | --- | --- |
| `accio` | 0 | 可用 |
| `accio-cn` | 0 | 可用 |
| `atomcode` | 0 | 可用 |
| `cline-free` | 0 | 可加载（本机登录态导入不可用） |
| `commandcode` | 0 | 可加载（本机登录态导入不可用） |
| `dumate` | 0 | 可加载（本机登录态导入不可用） |
| `lobsterai` | 0 | 可用 |
| `modelscope` | 0 | 可用 |
| `modelscope-intl` | 0 | 可用 |
| `officeace` | 0 | 可用 |
| `qoder` | 0 | 可加载（本机登录态导入不可用） |
| `qoder-intl` | 0 | 可加载（本机登录态导入不可用） |
| `quwork` | 0 | 可加载（本机登录态导入不可用） |
| `qwenwork` | 0 | 可加载（本机登录态导入不可用） |
| `qwenwork-intl` | 0 | 可加载（本机登录态导入不可用） |
| `raccoon` | 0 | 可加载（本机登录态导入不可用） |
| `workbuddy` | 0 | 可加载（本机登录态导入不可用） |
| `workbuddy-intl` | 0 | 可加载（本机登录态导入不可用） |
| `antigravity` | 1 | antigravity.acp.v1 |
| `autoclaw` | 1 | login.sms.v1 |
| `kuku` | 1 | resources.cookie-file.v1 |
| `loomy` | 1 | login.sms.v1 |
| `astudio` | 2 | login.sms.v1<br>login.captcha.geetest.v1 |
| `codearts` | 2 | http.codearts-session.v1<br>login.codearts.v1 |
| `doubaowork` | 2 | claim.doubao-tasks.v1<br>http.doubao-turn.v1 |
| `monkeycode` | 2 | http.managed-task.v1<br>crypto.monkeycode-cap.v1 |
| `monkeycode-intl` | 2 | http.managed-task.v1<br>crypto.monkeycode-cap.v1 |
| `trae` | 2 | login.managed.v1<br>login.loopback.v1 |
| `zcode` | 2 | verification.account.v1<br>verification.claim.v1 |
| `zcode-intl` | 2 | verification.account.v1<br>verification.claim.v1 |
| `autoclaw-intl` | 3 | login.managed.v1<br>login.loopback.v1<br>login.captcha.aliyun.v1 |
| `catpaw` | 3 | login.managed.v1<br>login.loopback.v1<br>http.catpaw-turn.v1 |
| `codar` | 3 | login.captcha.alicom4.v1<br>login.sms.v1<br>login.sms.alicom4.v1 |
| `kiro` | 3 | login.managed.v1<br>login.loopback.v1<br>credential.kiro-external-refresh.v1 |

## 桌面端专属能力（安卓无法真实提供）

- `native.helpers.v1` / `desktop.credentials.v1`：读取桌面客户端本地凭证与系统钥匙串。
- `desktop.launch.v1`：拉起桌面程序。
- `login.managed.v1` / `login.loopback.v1`：桌面端受托浏览器登录与本机回调。
- `http.*-turn.v1`：依赖主程序模拟客户端私有接口。

## 后续可补齐的宿主能力

1. `login.sms.v1` / `login.captcha.*`：短信与人机验证（交互式表单已由 `login.interaction.v1` 覆盖）。
2. `http.managed-task.v1` / `http.codearts-session.v1` / `crypto.*`：提供商专属接口。

## 插件登录怎么用

「账号 → 添加账号」里选中插件提供的 Provider 后，点 **插件登录**：

- 插件只给了授权地址（`login.forms.v1` 的网页授权）→ 用系统浏览器打开，宿主按插件给的间隔 `login.poll`，授权完成后自动落库。
- 插件给了声明式步骤（`login.interaction.v1` 的 `fields`）→ 宿主直接渲染成表单（`type: password` 用密码框），提交走 `login.submit`；插件返回下一步会继续刷新表单，直到 `Done`/`Failed`。
- 插件报错（缺少桌面能力、上游拒绝等）时原文显示在对话框中，不会被吞掉；也可以到「插件 → 详情 → 自检」看具体原因。

凭据落库后，后续对话请求由插件自己读取 `credentials`，与内置 Provider 行为一致。

## 其余 16 家为什么仍不能加载

按 manifest 的 `requires` 统计缺失能力出现次数（34 份 spec，占位能力计入宿主已声明）：

- `login.sms.v1`：4 家 —— 桌面代发的短信验证码通道。
- `login.managed.v1` / `login.loopback.v1`：各 4 家 —— 桌面受托浏览器登录与本机回调服务。
- `resources.cookie-file.v1`、`verification.*`、`crypto.*`、`http.*-turn.v1`、`login.captcha.*`、`antigravity.acp.v1`、`credit/claim` 等为单家或双家专属。
- `native.helpers.v1` / `desktop.credentials.v1` / `desktop.launch.v1` 已用兼容占位放行，但真实流程仍需逐家移植。

这些能力不是「宿主协议」而是「宿主替插件执行提供商私有流程」，桌面端用 Rust 一家家实现；安卓端只能提供通用协议宿主。剩余 16 家要么逐家移植主程序逻辑，要么在「账号」页用 OpenAI 兼容配置接入同类上游。
