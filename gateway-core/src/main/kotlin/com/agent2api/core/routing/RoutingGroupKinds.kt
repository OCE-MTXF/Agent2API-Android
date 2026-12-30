package com.agent2api.core.routing

/**
 * 路由组「模型种类」纯规则 —— 上游 v3.7.7 `speech` / `transcription`（以及既有的 image / embedding /
 * rerank / decision）在路由组里的种类映射、候选过滤、成员校验与入口报错语义的纯 Kotlin 暂存移植。
 *
 * 上游源（上游仓库 v3.7.7，`desktop-tauri/src-tauri/server/src/server/`）：
 *  - `core/routing_groups.rs:51-96`  `manifest()`：自定义提供商按「生效协议」把模型条目的 `kind` 改写为
 *    image / embedding / rerank / decision / speech / transcription；其余协议（含对话类与未知）原样保留。
 *  - `core/routing_groups.rs:102-135` `choices()`：按提供商列出自定义/对话候选模型，跳过 id 为空、
 *    同提供商内 ASCII 大小写重复、以及 image / embedding / speech / transcription / rerank / decision 六类模型。
 *  - `core/routing_groups.rs:119-127` 六类排除判定的实际顺序（speech 在 transcription 之前）。
 *  - `core/routing_groups.rs:287-298` `member_block_reason()`：image / embedding / rerank / decision
 *    四类成员在选路时被拦（文案见 [RoutingGroupKinds.memberBlockReason]）。
 *  - `core/routing_groups.rs:400-423` `validate_members()`：四类模型不能加入对话路由组（文案见
 *    [RoutingGroupKinds.memberRejection]）；**字面上不拒绝 speech / transcription**（见下方「移植口径」）。
 *  - `core/routing_groups.rs:539-544` `is_chat_model()`：非 image/embedding/rerank/decision 即视为对话模型
 *    （字面上 speech / transcription 也返回 true —— 上游原样，见 [RoutingGroupKinds.isChatModel]）。
 *  - `core/routing_groups.rs:450` `append_public()` 里的 `.filter(is_chat_model)`。
 *  - `core/providers/speech.rs:16-25` `model_is_speech()`：`kind`（缺省回落 `type`）ASCII 大小写不敏感等于
 *    `speech`，**或** `protocol` 满足 `is_speech_protocol`。
 *  - `core/providers/transcription.rs:16-25` `model_is_transcription()`：同形，等于 `transcription` / 转写协议。
 *  - `core/custom_providers.rs:135-205` 协议常量、`PROTOCOLS` 顺序、`is_speech_protocol`（tts / gemini_tts，
 *    **大小写敏感精确比较**）、`is_transcription_protocol`（transcription，精确比较）。
 *  - `api/pipeline.rs:178-213` `ResolveKind` 七种请求形态与 `routing_group()`：Chat 走 `group_for_model`
 *    （命中供应商前缀时改走精确入口），其余六种一律 `group_for_exact_model`。
 *  - `api/pipeline.rs:293-307` 非 Chat 请求缺 `model` 的 400 文案（嵌入 / 重排 / 决策 / 语音合成 / 语音转写）。
 *  - `api/pipeline.rs:284-288` + `request_stats/record.rs:53` `MAX_MODEL_CHARS = 256`：超长直接 400。
 *  - `api/pipeline.rs:368-377` + `core/upstream/provider_loop/dispatch.rs:51-57` 命中对话路由组后按请求
 *    形态的 7 条 400 文案（图片 / 嵌入 / 重排 / 决策 / 语音合成 / 语音转写）。
 *  - `api/pipeline.rs:499-573` 对话端点使用 speech-only / transcription-only 模型，以及语音合成 / 语音转写
 *    端点遇到非本类模型时的错误码（`tts_endpoint_required` / `transcription_endpoint_required` /
 *    `tts_not_supported` / `transcription_not_supported`）与逐类文案（均为 400）。
 *  - `core/models/shape.rs:20-22` `model_id()`：模型 id 只取 `id`，缺失给空串。
 *
 * 纯 Kotlin 约束：无 I/O、无 DB、无网络、无 Android 依赖、不读时钟、无全局可变状态；输出完全由入参决定。
 * 文件位于暂存目录 `android/.scratch/team/next-wave/3f70/routing-kinds/`，待冻结解除后原样落到
 * `gateway-core/src/main/kotlin/com/agent2api/core/routing/RoutingGroupKinds.kt`（包名已是
 * `com.agent2api.core.routing`，与 `ContextFailover.kt` 同包；全部顶层类型以 `Routing` 开头、内部
 * 助手一律 `rgk` 前缀，避免与现有代码撞名）。
 *
 * ── 移植口径与明确边界（接线层负责的部分见文件末） ────────────────────────────────────────
 *  - `protocol` 一律指「已按自定义提供商默认协议 + 模型级覆盖 + 映射解析后的生效协议」；本文件不解析
 *    自定义提供商配置（`custom_providers::effective_protocol_of_provider` 不在范围内），由调用方填进
 *    [RoutingCatalogModel.protocol]。
 *  - `kind` / `type` 字段按上游原样比较：**不 trim**、仅 ASCII 大小写不敏感（Rust `eq_ignore_ascii_case`）。
 *    `kind` 字段存在时以它为准（即便它不认识也不回落 `type`）；Kotlin 数据类无法区分「缺字段」与「null」，
 *    这里把 `kind == null` 视作缺字段并回落 `type`（唯一有意的简化）。
 *  - `choices()` 的上游排除依赖 `providers::images::model_is_image` 等六个判定；本文件只复刻其中
 *    「kind/type 声明 + 协议」这一层（对 speech / transcription 与上游逐字等价；image / embedding /
 *    rerank / decision 其余的能力位、`output_modalities`、`images*` 协议名等细则**不在本文件**）。
 *    调用方若已有更完整的 Android 判定（如 `ImageWireProtocol`），把它算好的最终种类填进
 *    [RoutingCatalogModel.resolvedKind]，即可让 [RoutingGroupKinds.choices] 直接采信。
 *  - speech / transcription 的「只在自定义提供商」限制、候选集枚举、`account_visible`、`capabilities`
 *    聚合、`model_enabled_with` 的全局规则评估均不在本文件：提供商可见性 / 账号数 / 模型启停由调用方
 *    预算好放进 [RoutingChoiceProvider] / [RoutingCatalogModel.enabled]。
 *  - `validate_members` 与 `member_block_reason` 的字面行为被保留：上游只拒绝 image / embedding /
 *    rerank / decision，**不拒绝 speech / transcription**；`is_chat_model()` 也不排除这两类。
 *    因此「对话路由组不能用于语音转写请求」由入口阶段的 [RoutingGroupKinds.groupBlockMessage] 兑现，
 *    而不是由成员校验兑现 —— 见测试与报告「上游字面怪癖」一节。
 */
object RoutingGroupKinds {

    // ── 协议常量（custom_providers.rs:135-195） ──────────────────────────────────────────────

    const val PROTOCOL_CHAT_COMPLETIONS: String = "chat_completions"
    const val PROTOCOL_RESPONSES: String = "responses"
    const val PROTOCOL_ANTHROPIC: String = "anthropic"
    const val PROTOCOL_GEMINI: String = "gemini"
    const val PROTOCOL_IMAGES: String = "images"
    const val PROTOCOL_IMAGES_EDITS: String = "images_edits"
    const val PROTOCOL_EMBEDDINGS: String = "embeddings"
    const val PROTOCOL_RERANK: String = "rerank"
    const val PROTOCOL_DECISIONS: String = "decisions"
    const val PROTOCOL_SYSTEMONE: String = "systemone"
    const val PROTOCOL_TTS: String = "tts"
    const val PROTOCOL_GEMINI_TTS: String = "gemini_tts"
    const val PROTOCOL_TRANSCRIPTION: String = "transcription"

    /** `PROTOCOLS`（custom_providers.rs:181-195），顺序即上游合法协议枚举/文案顺序。 */
    val PROTOCOLS: List<String> = listOf(
        PROTOCOL_CHAT_COMPLETIONS,
        PROTOCOL_RESPONSES,
        PROTOCOL_ANTHROPIC,
        PROTOCOL_GEMINI,
        PROTOCOL_IMAGES,
        PROTOCOL_IMAGES_EDITS,
        PROTOCOL_EMBEDDINGS,
        PROTOCOL_RERANK,
        PROTOCOL_DECISIONS,
        PROTOCOL_SYSTEMONE,
        PROTOCOL_TTS,
        PROTOCOL_GEMINI_TTS,
        PROTOCOL_TRANSCRIPTION,
    )

    /** `MAX_MODEL_CHARS`（request_stats/record.rs:53）：模型名上限，按 Unicode 码点计。 */
    const val MAX_MODEL_CHARS: Int = 256

    /** `custom_providers::is_speech_protocol`（:198-200）：精确、大小写敏感。 */
    fun isSpeechProtocol(protocol: String?): Boolean =
        protocol == PROTOCOL_TTS || protocol == PROTOCOL_GEMINI_TTS

    /** `custom_providers::is_transcription_protocol`（:203-205）：精确、大小写敏感。 */
    fun isTranscriptionProtocol(protocol: String?): Boolean = protocol == PROTOCOL_TRANSCRIPTION

    /** `images` 与 `images_edits` 在 `manifest()`（routing_groups.rs:63-68）里都归为 image。 */
    fun isImageProtocol(protocol: String?): Boolean =
        protocol == PROTOCOL_IMAGES || protocol == PROTOCOL_IMAGES_EDITS

    /** `decisions` 与 `systemone` 在 `manifest()`（routing_groups.rs:77-82）里都归为 decision。 */
    fun isDecisionProtocol(protocol: String?): Boolean =
        protocol == PROTOCOL_DECISIONS || protocol == PROTOCOL_SYSTEMONE

    // ── 种类映射（routing_groups.rs:51-96 manifest） ─────────────────────────────────────────

    /**
     * `manifest()` 里「生效协议 → 改写的 kind」：按上游 else-if 链顺序
     * images/images_edits → image、embeddings → embedding、rerank → rerank、
     * decisions/systemone → decision、tts/gemini_tts → speech、transcription → transcription。
     *
     * 返回 `null` 表示上游这一链**不改写**，条目的 `kind` 原样保留（含 chat、未知 kind、缺失 kind）。
     */
    fun manifestKindForProtocol(protocol: String?): RoutingModelKind? = when {
        isImageProtocol(protocol) -> RoutingModelKind.IMAGE
        protocol == PROTOCOL_EMBEDDINGS -> RoutingModelKind.EMBEDDING
        protocol == PROTOCOL_RERANK -> RoutingModelKind.RERANK
        isDecisionProtocol(protocol) -> RoutingModelKind.DECISION
        isSpeechProtocol(protocol) -> RoutingModelKind.SPEECH
        isTranscriptionProtocol(protocol) -> RoutingModelKind.TRANSCRIPTION
        else -> null
    }

    /**
     * 条目自带的 `kind`（缺省回落 `type`）映射成已知种类：ASCII 大小写不敏感、不 trim；
     * 不认识的值返回 `null`（上游六个 `model_is_*` 都不认识它，等同「没有声明」）。
     *
     * 注意 `chat` 不是上游任何排除/拦截判定里的值，只是为了让「普通对话模型」的保留规则可断言而收进枚举；
     * 未知值与 `chat` 在筛选语义上等价。
     */
    fun declaredKindOf(kind: String?, type: String?): RoutingModelKind? {
        val raw = kind ?: type ?: return null
        val lower = rgkAsciiLower(raw)
        return RoutingModelKind.entries.firstOrNull { it.wire == lower }
    }

    /**
     * 一条目录模型在 `manifest()` 之后的种类：`resolvedKind` 优先（调用方预算的最终种类）；
     * 否则生效协议命中 [manifestKindForProtocol] 就用该种类（改写 kind），再否则保留条目自带的 kind/type。
     */
    fun manifestKind(model: RoutingCatalogModel): RoutingModelKind? {
        model.resolvedKind?.let { return it }
        manifestKindForProtocol(model.protocol)?.let { return it }
        return declaredKindOf(model.kind, model.type)
    }

    /** `speech::model_is_speech`（speech.rs:16-25）：声明 `speech` 或协议为语音合成。 */
    fun isSpeechModel(model: RoutingCatalogModel): Boolean {
        model.resolvedKind?.let { return it == RoutingModelKind.SPEECH }
        return declaredKindOf(model.kind, model.type) == RoutingModelKind.SPEECH ||
            isSpeechProtocol(model.protocol)
    }

    /** `transcription::model_is_transcription`（transcription.rs:16-25）：声明 `transcription` 或协议为语音转写。 */
    fun isTranscriptionModel(model: RoutingCatalogModel): Boolean {
        model.resolvedKind?.let { return it == RoutingModelKind.TRANSCRIPTION }
        return declaredKindOf(model.kind, model.type) == RoutingModelKind.TRANSCRIPTION ||
            isTranscriptionProtocol(model.protocol)
    }

    // ── 路由组归属判定（routing_groups.rs:539-544、:119-127） ───────────────────────────────

    /**
     * `is_chat_model`（routing_groups.rs:539-544）：不是 image / embedding / rerank / decision 就算对话模型。
     * **上游字面如此**：speech / transcription 与未知/缺失种类都返回 `true`（说话模型是否真能进对话路由由
     * 入口阶段的 [endpointMismatch] 与选路阶段拦截，而不是这里）。
     */
    fun isChatModel(kind: RoutingModelKind?): Boolean = when (kind) {
        RoutingModelKind.IMAGE,
        RoutingModelKind.EMBEDDING,
        RoutingModelKind.RERANK,
        RoutingModelKind.DECISION,
        -> false
        else -> true
    }

    /**
     * `choices()` 的排除判定取反（routing_groups.rs:119-127）：六类非对话模型全部排除，
     * 普通对话（CHAT）与未知/缺失种类（`null`）保留。
     */
    fun isChoiceEligible(kind: RoutingModelKind?): Boolean = when (kind) {
        RoutingModelKind.IMAGE,
        RoutingModelKind.EMBEDDING,
        RoutingModelKind.RERANK,
        RoutingModelKind.DECISION,
        RoutingModelKind.SPEECH,
        RoutingModelKind.TRANSCRIPTION,
        -> false
        else -> true
    }

    /**
     * `choices()` 的纯数据版本（routing_groups.rs:102-135）：为每个提供商列出可加入对话路由组的模型。
     *
     * 逐条口径：
     *  1. 提供商 id 按字典序排序并去重（上游 `ids.sort(); ids.dedup()`；提供商 id 为 ASCII，与 Rust 字节序一致。
     *     调用方若传入重复的提供商条目，只保留排序后的第一条）。
     *  2. `visible == false`（上游 `account_visible` 为假）的提供商跳过。
     *  3. 每个模型：id 为空跳过；同一提供商内 id 按 **ASCII 小写** 去重，先出现者保留（`model_id(item)` 只看 `id`）。
     *  4. 种类（[manifestKind]）为 image / embedding / rerank / decision / speech / transcription 的跳过。
     *  5. 其余保留：`name` = 条目的 `name` 字段（含显式空串）缺失时回落 `model`；`enabled` 原样带出；
     *     `accountCount` 由提供商条目带出。
     *
     * 不在本函数内：`providerLabel`（上游 `providers::label_of`）、`capabilities`（上游 `capability::effective`）、
     * 全局模型启停规则（上游 `model_enabled_with` / `rules.default_enabled`）—— 由调用方预算后填入。
     */
    fun choices(providers: List<RoutingChoiceProvider>): List<RoutingChoice> {
        val ordered = providers.sortedBy { it.provider }.distinctBy { it.provider }
        val result = ArrayList<RoutingChoice>()
        for (entry in ordered) {
            if (!entry.visible) continue
            val seen = HashSet<String>()
            for (item in entry.models) {
                val model = item.id
                if (model.isEmpty()) continue
                if (!seen.add(rgkAsciiLower(model))) continue
                val kind = manifestKind(item)
                if (!isChoiceEligible(kind)) continue
                result.add(
                    RoutingChoice(
                        provider = entry.provider,
                        providerLabel = entry.providerLabel,
                        model = model,
                        name = item.name ?: model,
                        kind = kind,
                        accountCount = entry.accountCount,
                        enabled = item.enabled,
                    ),
                )
            }
        }
        return result
    }

    // ── 对话路由组成员校验（routing_groups.rs:287-298、:400-423、:450） ────────────────────────

    /**
     * `validate_members()` 的模型种类拒绝（routing_groups.rs:404-407），返回给保存/更新路由组时的错误文案。
     * image / embedding / rerank / decision 四类拒绝；**speech / transcription / chat / 缺失一律放行**
     * （上游原样：那四条 `if let Some(item) if model_is_*` 不含 speech / transcription）。
     */
    fun memberRejection(kind: RoutingModelKind?): String? = when (kind) {
        RoutingModelKind.IMAGE -> "对话路由组不能加入生图模型"
        RoutingModelKind.EMBEDDING -> "对话路由组不能加入嵌入模型"
        RoutingModelKind.RERANK -> "对话路由组不能加入重排模型"
        RoutingModelKind.DECISION -> "对话路由组不能加入决策模型"
        else -> null
    }

    /**
     * `member_block_reason()` 的模型种类拦截（routing_groups.rs:287-298），返回选路日志里的拦截原因。
     * 同样只有四类；speech / transcription / chat / 缺失不因种类被拦。
     */
    fun memberBlockReason(kind: RoutingModelKind?): String? = when (kind) {
        RoutingModelKind.IMAGE -> "生图模型不能用于对话路由"
        RoutingModelKind.EMBEDDING -> "嵌入模型不能用于对话路由"
        RoutingModelKind.RERANK -> "重排模型不能用于对话路由"
        RoutingModelKind.DECISION -> "决策模型不能用于对话路由"
        else -> null
    }

    // ── 入口阶段：请求形态 × 路由组 / 模型种类（pipeline.rs:178-213、:284-307、:368-377、:499-573） ──

    /**
     * 模型入口命中对话路由组后，按请求形态给出的 400 文案
     * （pipeline.rs:372-377；dispatch.rs:51-57 同文）。
     * Chat 返回 `null`；语音合成返回「对话路由组不能用于语音合成请求」，语音转写返回
     * 「对话路由组不能用于语音转写请求」—— 这就是「对话路由组不能用于语音转写」的落点。
     */
    fun groupBlockMessage(requestKind: RoutingRequestKind): String? = when (requestKind) {
        RoutingRequestKind.CHAT -> null
        RoutingRequestKind.IMAGE -> "对话路由组不能用于图片生成"
        RoutingRequestKind.EMBEDDING -> "对话路由组不能用于嵌入向量请求"
        RoutingRequestKind.RERANK -> "对话路由组不能用于重排请求"
        RoutingRequestKind.DECISION -> "对话路由组不能用于决策评估请求"
        RoutingRequestKind.SPEECH -> "对话路由组不能用于语音合成请求"
        RoutingRequestKind.TRANSCRIPTION -> "对话路由组不能用于语音转写请求"
    }

    /**
     * `ResolveKind::routing_group()`（pipeline.rs:189-213）：Chat 默认按模型名匹配（路由组名/前缀/包含规则），
     * 但请求名带已知供应商前缀时（`providerPrefixed == true`）只允许精确匹配；其余六种请求形态一律只做精确匹配，
     * 与是否带前缀无关。
     */
    fun groupLookup(requestKind: RoutingRequestKind, providerPrefixed: Boolean = false): RoutingGroupLookup =
        if (requestKind == RoutingRequestKind.CHAT && !providerPrefixed) {
            RoutingGroupLookup.MODEL
        } else {
            RoutingGroupLookup.EXACT_MODEL
        }

    /**
     * 客户端未点名 model 时，非对话形态请求的 400 文案（pipeline.rs:293-307）。
     * Chat 与 Image 不在此列（走上游默认模型回落链），返回 `null`。
     */
    fun missingModelMessage(requestKind: RoutingRequestKind): String? = when (requestKind) {
        RoutingRequestKind.EMBEDDING -> "嵌入请求必须指定 model"
        RoutingRequestKind.RERANK -> "重排请求必须指定 model"
        RoutingRequestKind.DECISION -> "决策请求必须指定 model"
        RoutingRequestKind.SPEECH -> "语音合成请求必须指定 model"
        RoutingRequestKind.TRANSCRIPTION -> "语音转写请求必须指定 model"
        RoutingRequestKind.CHAT, RoutingRequestKind.IMAGE -> null
    }

    /**
     * `resolve_model_for` 入口的超长模型名 400（pipeline.rs:284-288）：按 **Unicode 码点**计数，
     * 超过 [MAX_MODEL_CHARS]（即 ≥257）才报错；文案不回显模型名。
     */
    fun modelLengthRejection(model: String): String? {
        val count = model.codePointCount(0, model.length)
        return if (count > MAX_MODEL_CHARS) "模型名过长：最多 $MAX_MODEL_CHARS 个字符" else null
    }

    /**
     * 入口阶段「请求形态 vs 模型在各候选取向提供商上的种类」的 400 拒绝（pipeline.rs:499-573）。
     *
     * [providerModelKinds] 是上游 `providers`（该模型名的候选取向提供商集合）在各家上的 `provider_model_is_*`
     * 结果：`SPEECH` / `TRANSCRIPTION` / `IMAGE` / `EMBEDDING` / `RERANK` 对应真；`CHAT` 或 `null`
     * 表示「不是以上任何一类」。空列表 → 不判定（上游 `!providers.is_empty()` 门）。
     *
     * 本函数只移植 speech / transcription 相关的分支（Chat 误用音频模型、Speech 端点、Transcription 端点）：
     *  - `CHAT`：全部提供商都是 speech → `tts_endpoint_required`；否则全部都是 transcription →
     *    `transcription_endpoint_required`；混合或含其他 → `null`。
     *  - `SPEECH`：至少一家是 speech → `null`；否则按「全部 image → 全部 embedding → 全部 rerank →
     *    全部 transcription → 兜底」给 `tts_not_supported` 文案（顺序与 pipeline.rs:527-545 一致）。
     *  - `TRANSCRIPTION`：至少一家是 transcription → `null`；否则按「全部 image → 全部 embedding →
     *    全部 rerank → 全部 speech → 兜底」给 `transcription_not_supported` 文案（:554-572）。
     *  - `IMAGE` / `EMBEDDING` / `RERANK` / `DECISION`：不在本次移植范围，返回 `null`。
     *
     * 调用时序注意：上游在 Chat 分支里先判 image/embedding/rerank/decision 的 `*_endpoint_required`
     * （pipeline.rs:46x-498），再到 speech / transcription；接线时须保持该先后顺序，其他分支由它们各自的
     * 移植件负责。命中路由组的情况先于本函数，用 [groupBlockMessage]。
     */
    fun endpointMismatch(
        requestKind: RoutingRequestKind,
        model: String,
        providerModelKinds: List<RoutingModelKind?>,
    ): RoutingEndpointError? {
        if (providerModelKinds.isEmpty()) return null
        return when (requestKind) {
            RoutingRequestKind.CHAT -> when {
                providerModelKinds.all { it == RoutingModelKind.SPEECH } -> RoutingEndpointError(
                    code = "tts_endpoint_required",
                    message = "模型 '$model' 是语音合成模型，请使用 POST /v1/audio/speech",
                )
                providerModelKinds.all { it == RoutingModelKind.TRANSCRIPTION } -> RoutingEndpointError(
                    code = "transcription_endpoint_required",
                    message = "模型 '$model' 是语音转写模型，请使用 POST /v1/audio/transcriptions",
                )
                else -> null
            }

            RoutingRequestKind.SPEECH -> {
                if (providerModelKinds.any { it == RoutingModelKind.SPEECH }) return null
                val message = when {
                    providerModelKinds.all { it == RoutingModelKind.IMAGE } ->
                        "模型 '$model' 是图片模型，请使用 POST /v1/images/generations 或 POST /v1/images/edits"
                    providerModelKinds.all { it == RoutingModelKind.EMBEDDING } ->
                        "模型 '$model' 是嵌入模型，请使用 POST /v1/embeddings"
                    providerModelKinds.all { it == RoutingModelKind.RERANK } ->
                        "模型 '$model' 是重排模型，请使用 POST /v1/rerank"
                    providerModelKinds.all { it == RoutingModelKind.TRANSCRIPTION } ->
                        "模型 '$model' 是语音转写模型，请使用 POST /v1/audio/transcriptions"
                    else ->
                        "模型 '$model' 不是语音合成模型，请使用对话接口或在模型管理中将其协议调整为 Speech"
                }
                RoutingEndpointError(code = "tts_not_supported", message = message)
            }

            RoutingRequestKind.TRANSCRIPTION -> {
                if (providerModelKinds.any { it == RoutingModelKind.TRANSCRIPTION }) return null
                val message = when {
                    providerModelKinds.all { it == RoutingModelKind.IMAGE } ->
                        "模型 '$model' 是图片模型，请使用 POST /v1/images/generations 或 POST /v1/images/edits"
                    providerModelKinds.all { it == RoutingModelKind.EMBEDDING } ->
                        "模型 '$model' 是嵌入模型，请使用 POST /v1/embeddings"
                    providerModelKinds.all { it == RoutingModelKind.RERANK } ->
                        "模型 '$model' 是重排模型，请使用 POST /v1/rerank"
                    providerModelKinds.all { it == RoutingModelKind.SPEECH } ->
                        "模型 '$model' 是语音合成模型，请使用 POST /v1/audio/speech"
                    else ->
                        "模型 '$model' 不是语音转写模型，请使用对话接口或在模型管理中将其协议调整为 Transcription"
                }
                RoutingEndpointError(code = "transcription_not_supported", message = message)
            }

            RoutingRequestKind.IMAGE,
            RoutingRequestKind.EMBEDDING,
            RoutingRequestKind.RERANK,
            RoutingRequestKind.DECISION,
            -> null
        }
    }

    // ── 内部助手（rgk 前缀：避免与接线后同包/邻包的既有名冲突） ──────────────────────────────

    /** Rust `eq_ignore_ascii_case` / `to_ascii_lowercase` 的纯 ASCII 版本（不碰非 ASCII 字符）。 */
    private fun rgkAsciiLower(value: String): String {
        var changed = false
        val out = CharArray(value.length)
        for (i in value.indices) {
            val c = value[i]
            if (c in 'A'..'Z') {
                changed = true
                out[i] = (c.code + 32).toChar()
            } else {
                out[i] = c
            }
        }
        return if (changed) String(out) else value
    }
}

/** 模型种类（`kind` 字段的已知值；枚举顺序无关语义，[wire] 为上游字面量）。 */
enum class RoutingModelKind(val wire: String) {
    /** 普通对话模型（`kind: "chat"`；上游筛选里与未知/缺失同类，保留进 choices）。 */
    CHAT("chat"),
    IMAGE("image"),
    EMBEDDING("embedding"),
    RERANK("rerank"),
    DECISION("decision"),
    /** v3.7.7 新形态：语音合成（`/v1/audio/speech`）。 */
    SPEECH("speech"),
    /** v3.7.7 新形态：语音转写（`/v1/audio/transcriptions`）。 */
    TRANSCRIPTION("transcription"),
    ;

    override fun toString(): String = wire
}

/**
 * 一条目录模型（上游 `manifest()` 产出的 `Value` 条目）的纯数据形态。
 *
 * @param id `id` 字段的文本形态（`model_id()`，缺失为空串）
 * @param name `name` 字段（可缺失；保留显式空串语义，`choices()` 里缺失才回落 [id]）
 * @param kind 条目的 `kind` 字段原文（自定义提供商模型条目上声明的种类；可缺失）
 * @param type 条目的 `type` 字段原文（`kind` 缺失时回落；`kind` 存在时不看 `type`）
 * @param protocol 该模型的生效协议（供应商默认协议 + 模型级覆盖 + 映射解析后的结果，由调用方预算）
 * @param enabled 模型在当前目录里的启用态（上游 `model_enabled_with` 的结果；由调用方预算）
 * @param resolvedKind 调用方已用更完整规则算好的最终种类；非空时 [RoutingGroupKinds.manifestKind]
 *                    与两个 `is*Model` 直接采信它，不再走纯 kind/type/协议规则
 */
data class RoutingCatalogModel(
    val id: String,
    val name: String? = null,
    val kind: String? = null,
    val type: String? = null,
    val protocol: String? = null,
    val enabled: Boolean = true,
    val resolvedKind: RoutingModelKind? = null,
)

/**
 * `choices()` 处理前的一家提供商：`provider` 为提供商 id，`providerLabel` 为展示名（上游 `providers::label_of`），
 * `accountCount` 为该提供商名下账号数，`visible` 对应上游 `account_visible(&provider)`。
 */
data class RoutingChoiceProvider(
    val provider: String,
    val providerLabel: String = "",
    val models: List<RoutingCatalogModel> = emptyList(),
    val accountCount: Int = 0,
    val visible: Boolean = true,
)

/**
 * `choices()` 的一项（routing_groups.rs:129-131 的字段子集）：
 * `name` 已按「`name` 字段缺失才回落 `model`」解析；`kind` 是解析后的已知种类（未知/缺失为 `null`）。
 * 上游同项的 `capabilities` 聚合不在本文件（见对象头「移植口径」）。
 */
data class RoutingChoice(
    val provider: String,
    val providerLabel: String,
    val model: String,
    val name: String,
    val kind: RoutingModelKind?,
    val accountCount: Int,
    val enabled: Boolean,
)

/** 请求形态（pipeline.rs:178-186 `ResolveKind`，顺序一致）。 */
enum class RoutingRequestKind {
    CHAT,
    IMAGE,
    EMBEDDING,
    RERANK,
    DECISION,
    SPEECH,
    TRANSCRIPTION,
}

/** 某请求形态按模型名找路由组的方式（pipeline.rs:189-213）。 */
enum class RoutingGroupLookup {
    /** `group_for_model`：路由组名/前缀/包含规则都可命中（Chat 且非供应商前缀）。 */
    MODEL,

    /** `group_for_exact_model`：只认精确入口名（Chat 带供应商前缀，以及其余六种请求形态）。 */
    EXACT_MODEL,
}

/** 入口阶段的一条 400 错误（`code` 为上游 `with_code(...)`，`message` 为上游文案原文）。 */
data class RoutingEndpointError(val code: String, val message: String)
