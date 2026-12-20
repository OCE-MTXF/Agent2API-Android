# WASM 提供商插件在安卓端的支持矩阵

安卓版与桌面端共用同一套提供商 WASM 插件（`agent2api-wasm-<id>`，ABI 版本 1）。宿主的 manifest 能力（`requires`）决定插件能否启动；缺失能力会在插件页红色列出并禁止自检。

当前 **20 / 34** 家可加载，其中 7 家只用宿主通用协议（`accio`、`accio-cn`、`atomcode`、`lobsterai`、`modelscope`、`modelscope-intl`、`officeace`），14 家额外声明了桌面端能力或短信登录能力，安卓端以「兼容占位 / 实验性实现」方式放行。

宿主已声明的能力（33）：http.v1、http.timeout.v1、accounts.cas.v1、accounts.identity.v1、clock.v1、random.v1、catalog.v1、catalog.accounts.v1、errors.v1、state.v1、settings.v1、settings.schema.v1、chat.stream.v1、resources.v1、runtime.architecture.v1、login.forms.v1、login.interaction.v1、login.callback.v1、login.sms.v1、request.context.v1、runtime.platform.v1、locks.v1、sessions.v1、runtime.client-fingerprint.v1、resources.fetch-public.v1、http.account-origin.v1、checkin.rolling.v1、tasks.v1、images.v1、protocol.convert.v1、native.helpers.v1、desktop.credentials.v1、desktop.launch.v1。

> `checkin.rolling.v1`、`tasks.v1`、`images.v1`、`protocol.convert.v1` 属于宿主承担契约的能力：安卓端没有签到、任务、生图入口，协议转换由宿主自己的编码器完成，插件不会在这些路径上被调用。对纯聊天场景是安全的，但不等于完整实现。

> `native.helpers.v1`、`desktop.credentials.v1`、`desktop.launch.v1` 属于**兼容占位**：声明它们只是让插件能通过能力协商启动；一旦插件真的走到「导入桌面本机登录态」「拉起桌面客户端」「原生辅助轮换」这些路径，宿主会返回 `native_helper_unavailable`（账号对话框里提示改用令牌登录或网页登录）。因此这些家可以加载、可以用令牌/网页登录、可以聊天，但**不能**从桌面客户端导入现成登录态。

> `login.interaction.v1` 已接通：账号对话框里的「插件登录」会走 `PluginLoginFlow`（宿主生成流程标识 → 插件返回授权地址与轮询间隔 → 系统浏览器授权 → 轮询取回凭据写入账号）。

> **修正**：上面「可以聊天」的说法对 `catpaw` 不成立。`catpaw` 的聊天依赖 `http.catpaw-turn.v1`，桌面端这一能力由宿主内置的 `wasm/catpaw_turn` 引擎提供（33 个文件约 5600 行 Rust：会话注册表、worker、SSE 转写、工具证据、输出视图、结算与清理），并不是插件自己能完成的一次普通 `chat` 调用。安卓端目前只把它作为能力占位放行，实际发起对话会得到明确的「原生辅助能力不可用」提示。要真正支持，需要把该回合引擎移植成 Kotlin 的对应实现，属于独立工程，不能靠补一个钩子解决。

> `login.sms.v1` 已接通（**实验性**）：「短信验证码登录（实验）」入口把 `login.sms.send` / `login.sms.verify` 转给插件的 `admin.action`，宿主只做手机号/验证码表单与账号落库；手机号校验、重发冷却、票据与人机验证 challenge 都由插件自己负责。目前没有真实手机号可测，只验证了插件侧对 `admin.action` 的应答形状（`autoclaw` 的 `login.start` 会明确回「请使用手机验证码登录」，说明短信通道才是它的预期入口）。

> `login.managed.v1` / `login.loopback.v1` 未声明：桌面宿主给托管登录配了一组 **Provider 私有原生 helper**（如 `login.trae.context.prepare` / `login.trae.exchange`、`login.kiro.exchange`、`login.autoclaw.authorization`），负责在宿主侧完成 PKCE、授权码换令牌与账号归一化；插件只负责校验宿主上下文并发布步骤。安卓端没有这批私有实现，声明这两个能力的插件会因为「所需主程序能力暂不可用」被拦下——`trae` 因此回到缺口表（需要账号时仍可用 OpenAI 兼容配置接入同类上游）。

| 提供商 | 缺失能力数 | 缺少的能力 |
| --- | --- | --- |
| `accio` | 0 | 可用 |
| `accio-cn` | 0 | 可用 |
| `atomcode` | 0 | 可用 |
| `autoclaw` | 0 | 可用（短信验证码登录，实验性） |
| `cline-free` | 0 | 可加载（本机登录态导入不可用） |
| `commandcode` | 0 | 可加载（本机登录态导入不可用） |
| `dumate` | 0 | 可加载（本机登录态导入不可用） |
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
| `workbuddy` | 0 | 可加载（本机登录态导入不可用） |
| `workbuddy-intl` | 0 | 可加载（本机登录态导入不可用） |
| `antigravity` | 1 | antigravity.acp.v1 |
| `astudio` | 1 | login.captcha.geetest.v1 |
| `kuku` | 1 | resources.cookie-file.v1 |
| `codearts` | 2 | http.codearts-session.v1<br>login.codearts.v1 |
| `doubaowork` | 2 | claim.doubao-tasks.v1<br>http.doubao-turn.v1 |
| `monkeycode` | 2 | http.managed-task.v1<br>crypto.monkeycode-cap.v1 |
| `monkeycode-intl` | 2 | http.managed-task.v1<br>crypto.monkeycode-cap.v1 |
| `zcode` | 2 | verification.account.v1<br>verification.claim.v1 |
| `zcode-intl` | 2 | verification.account.v1<br>verification.claim.v1 |
| `autoclaw-intl` | 3 | login.managed.v1<br>login.loopback.v1<br>login.captcha.aliyun.v1 |
| `catpaw` | 3 | login.managed.v1<br>login.loopback.v1<br>http.catpaw-turn.v1 |
| `codar` | 3 | login.captcha.alicom4.v1<br>login.sms.alicom4.v1 |
| `kiro` | 3 | login.managed.v1<br>login.loopback.v1<br>credential.kiro-external-refresh.v1 |

## 桌面端专属能力（安卓无法真实提供）

- `native.helpers.v1` / `desktop.credentials.v1`：读取桌面客户端本地凭证与系统钥匙串。
- `desktop.launch.v1`：拉起桌面程序。
- `login.captcha.*`：桌面端代过阿里云/极验/阿里云短信的人机验证（`login.managed.v1`、`login.loopback.v1` 已由宿主自实现，不再此列）。
- `http.*-turn.v1`：依赖主程序模拟客户端私有接口。
- `login.captcha.*`：桌面端代过阿里云/极验/阿里云短信的人机验证。

## 后续可补齐的宿主能力

1. `login.captcha.*`：人机验证 challenge 的渲染与 ticket 透传（`login.sms.v1` 已支持 `captcha` 字段透传，但还不懂 challenge 的结构）。
2. `http.managed-task.v1` / `http.codearts-session.v1` / `crypto.*`：提供商专属接口。

## 插件登录怎么用

「账号 → 添加账号」里选中插件提供的 Provider 后，点 **插件登录**：

- 插件只给了授权地址（`login.forms.v1` 的网页授权）→ 用系统浏览器打开，宿主按插件给的间隔 `login.poll`，授权完成后自动落库。
- 插件给了声明式步骤（`login.interaction.v1` 的 `fields`）→ 宿主直接渲染成表单（`type: password` 用密码框），提交走 `login.submit`；插件返回下一步会继续刷新表单，直到 `Done`/`Failed`。
- 插件报错（缺少桌面能力、上游拒绝等）时原文显示在对话框中，不会被吞掉；也可以到「插件 → 详情 → 自检」看具体原因。

声明了 `login.sms.v1` 的 Provider（目前 `autoclaw`、`loomy`）还会多出 **短信验证码登录（实验）** 入口：填国家码与手机号 → 发送验证码 → 填验证码登录，成功后账号自动落库。

凭据落库后，后续对话请求由插件自己读取 `credentials`，与内置 Provider 行为一致。

## 其余 13 家：逐家缺口（来自上游 `wasm/<id>/wasm.json`）

| Provider | 缺少的能力 | 声明的桌面 helper | 托管登录 profile |
| --- | --- | --- | --- |
| `antigravity` | `antigravity.acp.v1` | — | — |
| `astudio` | `login.captcha.geetest.v1` | `desktop.credentials.astudio.v1` | — |
| `autoclaw-intl` | `login.managed.v1`<br>`login.loopback.v1`<br>`login.captcha.aliyun.v1` | `desktop.credentials.autoclaw-intl.v1`<br>`desktop.refresh.autoclaw-intl.v1` | `autoclaw-intl.zai.v1` |
| `catpaw` | `login.managed.v1`<br>`login.loopback.v1`<br>`http.catpaw-turn.v1` | `desktop.credentials.catpaw.v1` | `catpaw.passport.v1` |
| `codar` | `login.captcha.alicom4.v1`<br>`login.sms.alicom4.v1` | `desktop.credentials.codar.v1` | — |
| `codearts` | `http.codearts-session.v1`<br>`login.codearts.v1` | — | — |
| `doubaowork` | `claim.doubao-tasks.v1`<br>`http.doubao-turn.v1` | `desktop.credentials.doubaowork.v1` | — |
| `kiro` | `login.managed.v1`<br>`login.loopback.v1`<br>`credential.kiro-external-refresh.v1` | `desktop.credentials.kiro.v1`<br>`desktop.refresh.kiro.v1` | `kiro.portal.v1`、`kiro.aws.v1` |
| `kuku` | `resources.cookie-file.v1` | `desktop.credentials.kuku.v1` | — |
| `monkeycode` / `monkeycode-intl` | `http.managed-task.v1`<br>`crypto.monkeycode-cap.v1` | — | — |
| `trae` | `login.managed.v1`<br>`login.loopback.v1`<br>+ 私有 helper `login.trae.*` | — | `trae.pkce.v1` |
| `zcode` / `zcode-intl` | `verification.account.v1`<br>`verification.claim.v1` | — | — |

结论（按可移植性排序）：

1. **本机 loopback 只是外壳**：`trae`、`autoclaw-intl`、`catpaw`、`kiro` 的授权段都走 `127.0.0.1` 回环，但真正的 PKCE、授权码换令牌、账号归一化是桌面宿主的 **Provider 私有 helper**（`login.trae.*`、`login.kiro.exchange` 等），安卓端需要逐家移植这层私有实现才能放开 `login.managed.v1`。
2. **需要渲染第三方人机验证**：`astudio`（极验）、`codar`（阿里云短信）、`autoclaw-intl`（阿里云滑块）。
3. **依赖桌面本地资源**：`kuku` 读取本机浏览器 Cookie 数据库（安卓用户机器上没有那份库）。
4. **依赖本地可执行程序或私有协议**：`antigravity`（本机 `agy` CLI 的 ACP）、`codearts`、`doubaowork`、`monkeycode`（`*-turn` / 私有加密）、`zcode`（验证码换券）。

这四类都不是「补一个通用宿主方法」能解决的；安卓端要么逐家移植主程序逻辑（每家几百到上千行 Rust ↔ Kotlin），要么在「账号」页用 OpenAI 兼容配置接入同类上游。当前剧本：**20 家开箱即用 + 4 家短信登录 + 其余按上表原因明确标注**。

## 插件安装入口

插件页提供四条路径：粘贴 zip 地址、选择本地 zip、「官方发布」和「检查更新」。后两者读取 [`Agent2Builder/agent2api-providers-releases`](https://github.com/Agent2Builder/agent2api-providers-releases) 的最近发布，把 `agent2api-wasm-<providerId>-<version>-wasm32-unknown-unknown.zip` 解析成每个提供商可下载的最新版本；点「下载」复用 `PluginManager.installFromUrl`，与手动粘贴地址完全同一条链路。「检查更新」把已安装插件的清单版本与发布版本按语义化版本比较，可更新的插件卡片上会出现「更新 vX」按钮，更新同样是重新安装同一个包（覆盖 `files/plugins/<packId>` 并重新加载）。解析、取最新与版本比较的逻辑在 `PluginReleaseCatalog`（`isNewer`），有单测覆盖。
