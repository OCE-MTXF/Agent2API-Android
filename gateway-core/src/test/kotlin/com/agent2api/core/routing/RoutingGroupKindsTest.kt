package com.agent2api.core.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RoutingGroupKinds] 的独立单测（JUnit 4.13.2，无 Gradle）。
 *
 * 用例依据的源锚点（上游 v3.7.7 `desktop-tauri/src-tauri/server/src/server/`）在各测试注释里逐条标注；
 * 上游 `routing_groups.rs` 自带的 `#[cfg(test)]` 里**没有** speech / transcription 用例（:546-780 只测
 * 顺序/手动模式），所以这里按上游源码语义（`manifest()` :51-96、`choices()` :102-135、`is_chat_model()`
 * :539-544、`validate_members()` :400-423、`member_block_reason()` :287-298、`pipeline.rs` :178-213 /
 * :284-307 / :368-377 / :499-573、`speech.rs` :16-25、`transcription.rs` :16-25、`custom_providers.rs`
 * :135-205）逐条构造等价用例，并覆盖边界（大小写、空格、缺失、重复、冲突、空集合）。
 */
class RoutingGroupKindsTest {

    // ── 小工具：构造目录模型 ───────────────────────────────────────────────────────────────

    private fun model(
        id: String = "m",
        name: String? = null,
        kind: String? = null,
        type: String? = null,
        protocol: String? = null,
        enabled: Boolean = true,
        resolvedKind: RoutingModelKind? = null,
    ): RoutingCatalogModel = RoutingCatalogModel(
        id = id,
        name = name,
        kind = kind,
        type = type,
        protocol = protocol,
        enabled = enabled,
        resolvedKind = resolvedKind,
    )

    private fun provider(
        id: String,
        label: String = "$id-label",
        models: List<RoutingCatalogModel> = emptyList(),
        accountCount: Int = 0,
        visible: Boolean = true,
    ): RoutingChoiceProvider = RoutingChoiceProvider(
        provider = id,
        providerLabel = label,
        models = models,
        accountCount = accountCount,
        visible = visible,
    )

    private fun assertChoiceError(expected: RoutingEndpointError?, actual: RoutingEndpointError?) {
        if (expected == null) {
            assertNull(actual)
        } else {
            assertNotNull(actual)
            assertEquals(expected.code, actual!!.code)
            assertEquals(expected.message, actual.message)
        }
    }

    // ── 1. 协议常量与谓词（custom_providers.rs:135-205） ──────────────────────────────────────

    @Test
    fun protocolsListMatchesUpstreamOrder() {
        assertEquals(
            listOf(
                "chat_completions", "responses", "anthropic", "gemini", "images", "images_edits",
                "embeddings", "rerank", "decisions", "systemone", "tts", "gemini_tts", "transcription",
            ),
            RoutingGroupKinds.PROTOCOLS,
        )
        assertEquals(13, RoutingGroupKinds.PROTOCOLS.size)
        // 常量字面量与 custom_providers.rs:136-178 一一对应
        assertEquals("chat_completions", RoutingGroupKinds.PROTOCOL_CHAT_COMPLETIONS)
        assertEquals("responses", RoutingGroupKinds.PROTOCOL_RESPONSES)
        assertEquals("anthropic", RoutingGroupKinds.PROTOCOL_ANTHROPIC)
        assertEquals("gemini", RoutingGroupKinds.PROTOCOL_GEMINI)
        assertEquals("images", RoutingGroupKinds.PROTOCOL_IMAGES)
        assertEquals("images_edits", RoutingGroupKinds.PROTOCOL_IMAGES_EDITS)
        assertEquals("embeddings", RoutingGroupKinds.PROTOCOL_EMBEDDINGS)
        assertEquals("rerank", RoutingGroupKinds.PROTOCOL_RERANK)
        assertEquals("decisions", RoutingGroupKinds.PROTOCOL_DECISIONS)
        assertEquals("systemone", RoutingGroupKinds.PROTOCOL_SYSTEMONE)
        assertEquals("tts", RoutingGroupKinds.PROTOCOL_TTS)
        assertEquals("gemini_tts", RoutingGroupKinds.PROTOCOL_GEMINI_TTS)
        assertEquals("transcription", RoutingGroupKinds.PROTOCOL_TRANSCRIPTION)
    }

    @Test
    fun speechProtocolPredicateIsExactAndCaseSensitive() {
        assertTrue(RoutingGroupKinds.isSpeechProtocol("tts"))
        assertTrue(RoutingGroupKinds.isSpeechProtocol("gemini_tts"))
        assertFalse(RoutingGroupKinds.isSpeechProtocol("transcription"))
        assertFalse(RoutingGroupKinds.isSpeechProtocol("TTS"))
        assertFalse(RoutingGroupKinds.isSpeechProtocol("Gemini_TTS"))
        assertFalse(RoutingGroupKinds.isSpeechProtocol(" tts"))
        assertFalse(RoutingGroupKinds.isSpeechProtocol("tts "))
        assertFalse(RoutingGroupKinds.isSpeechProtocol("chat_completions"))
        assertFalse(RoutingGroupKinds.isSpeechProtocol(""))
        assertFalse(RoutingGroupKinds.isSpeechProtocol(null))
    }

    @Test
    fun transcriptionProtocolPredicateIsExactAndCaseSensitive() {
        assertTrue(RoutingGroupKinds.isTranscriptionProtocol("transcription"))
        assertFalse(RoutingGroupKinds.isTranscriptionProtocol("Transcription"))
        assertFalse(RoutingGroupKinds.isTranscriptionProtocol("transcriptions"))
        assertFalse(RoutingGroupKinds.isTranscriptionProtocol(" transcription"))
        assertFalse(RoutingGroupKinds.isTranscriptionProtocol("tts"))
        assertFalse(RoutingGroupKinds.isTranscriptionProtocol("gemini_tts"))
        assertFalse(RoutingGroupKinds.isTranscriptionProtocol("responses"))
        assertFalse(RoutingGroupKinds.isTranscriptionProtocol(""))
        assertFalse(RoutingGroupKinds.isTranscriptionProtocol(null))
    }

    @Test
    fun imageAndDecisionProtocolGroupsCoverBothAliases() {
        assertTrue(RoutingGroupKinds.isImageProtocol("images"))
        assertTrue(RoutingGroupKinds.isImageProtocol("images_edits"))
        assertFalse(RoutingGroupKinds.isImageProtocol("image"))
        assertTrue(RoutingGroupKinds.isDecisionProtocol("decisions"))
        assertTrue(RoutingGroupKinds.isDecisionProtocol("systemone"))
        assertFalse(RoutingGroupKinds.isDecisionProtocol("decision"))
    }

    // ── 2. manifest 种类映射（routing_groups.rs:51-96） ────────────────────────────────────────

    @Test
    fun manifestKindForProtocolMapsUpstreamNonChatProtocols() {
        assertEquals(RoutingModelKind.IMAGE, RoutingGroupKinds.manifestKindForProtocol("images"))
        assertEquals(RoutingModelKind.IMAGE, RoutingGroupKinds.manifestKindForProtocol("images_edits"))
        assertEquals(RoutingModelKind.EMBEDDING, RoutingGroupKinds.manifestKindForProtocol("embeddings"))
        assertEquals(RoutingModelKind.RERANK, RoutingGroupKinds.manifestKindForProtocol("rerank"))
        assertEquals(RoutingModelKind.DECISION, RoutingGroupKinds.manifestKindForProtocol("decisions"))
        assertEquals(RoutingModelKind.DECISION, RoutingGroupKinds.manifestKindForProtocol("systemone"))
        // v3.7.7 新增两枝：:83-86 speech、:87-90 transcription
        assertEquals(RoutingModelKind.SPEECH, RoutingGroupKinds.manifestKindForProtocol("tts"))
        assertEquals(RoutingModelKind.SPEECH, RoutingGroupKinds.manifestKindForProtocol("gemini_tts"))
        assertEquals(RoutingModelKind.TRANSCRIPTION, RoutingGroupKinds.manifestKindForProtocol("transcription"))
    }

    @Test
    fun manifestKindForProtocolKeepsKindForChatAndUnknownProtocols() {
        // 上游 manifest() 的 else-if 链对这四类对话协议与未知协议都不改写 kind → 返回 null
        assertNull(RoutingGroupKinds.manifestKindForProtocol("chat_completions"))
        assertNull(RoutingGroupKinds.manifestKindForProtocol("responses"))
        assertNull(RoutingGroupKinds.manifestKindForProtocol("anthropic"))
        assertNull(RoutingGroupKinds.manifestKindForProtocol("gemini"))
        assertNull(RoutingGroupKinds.manifestKindForProtocol("some-future-protocol"))
        // 协议比较精确大小写：大写的 "TTS" 不是语音合成协议，不触发改写
        assertNull(RoutingGroupKinds.manifestKindForProtocol("TTS"))
        assertNull(RoutingGroupKinds.manifestKindForProtocol(""))
        assertNull(RoutingGroupKinds.manifestKindForProtocol(null))
    }

    @Test
    fun declaredKindOfIsAsciiCaseInsensitiveForKindAndType() {
        assertEquals(RoutingModelKind.SPEECH, RoutingGroupKinds.declaredKindOf("speech", null))
        assertEquals(RoutingModelKind.SPEECH, RoutingGroupKinds.declaredKindOf("SPEECH", null))
        assertEquals(RoutingModelKind.SPEECH, RoutingGroupKinds.declaredKindOf("SpEeCh", null))
        assertEquals(RoutingModelKind.SPEECH, RoutingGroupKinds.declaredKindOf(null, "speech"))
        assertEquals(RoutingModelKind.TRANSCRIPTION, RoutingGroupKinds.declaredKindOf("Transcription", null))
        assertEquals(RoutingModelKind.TRANSCRIPTION, RoutingGroupKinds.declaredKindOf(null, "TRANSCRIPTION"))
        assertEquals(RoutingModelKind.CHAT, RoutingGroupKinds.declaredKindOf("chat", null))
        assertEquals(RoutingModelKind.IMAGE, RoutingGroupKinds.declaredKindOf("IMAGE", null))
        assertEquals(RoutingModelKind.EMBEDDING, RoutingGroupKinds.declaredKindOf("embedding", null))
        assertEquals(RoutingModelKind.RERANK, RoutingGroupKinds.declaredKindOf("rerank", null))
        assertEquals(RoutingModelKind.DECISION, RoutingGroupKinds.declaredKindOf("decision", null))
    }

    @Test
    fun declaredKindOfPrefersKindOverType() {
        // 上游 `model.get("kind").or_else(|| model.get("type"))`：kind 存在就不看 type
        assertEquals(RoutingModelKind.CHAT, RoutingGroupKinds.declaredKindOf("chat", "speech"))
        assertEquals(RoutingModelKind.SPEECH, RoutingGroupKinds.declaredKindOf("speech", "transcription"))
        // kind 存在但不认识：不回落 type（与上游 and_then(as_str) 结果 None 一致）
        assertNull(RoutingGroupKinds.declaredKindOf("mystery", "speech"))
    }

    @Test
    fun declaredKindOfDoesNotTrimAndUnknownOrMissingIsNull() {
        // Rust eq_ignore_ascii_case 不做修剪
        assertNull(RoutingGroupKinds.declaredKindOf(" speech", null))
        assertNull(RoutingGroupKinds.declaredKindOf("speech ", null))
        assertNull(RoutingGroupKinds.declaredKindOf(null, " transcription"))
        assertNull(RoutingGroupKinds.declaredKindOf("", null))
        assertNull(RoutingGroupKinds.declaredKindOf("foo", null))
        assertNull(RoutingGroupKinds.declaredKindOf(null, null))
        // 非 ASCII 不做大小写折叠（例如带重音的 İ 不会变成 i）
        assertNull(RoutingGroupKinds.declaredKindOf("\u0130", null))
    }

    @Test
    fun manifestKindOverridesDeclaredKindWithProtocolKind() {
        // manifest()：自定义提供商按生效协议改写 kind，即使条目原本声明了别的 kind
        assertEquals(
            RoutingModelKind.SPEECH,
            RoutingGroupKinds.manifestKind(model(kind = "chat", protocol = "tts")),
        )
        assertEquals(
            RoutingModelKind.SPEECH,
            RoutingGroupKinds.manifestKind(model(kind = "chat", protocol = "gemini_tts")),
        )
        assertEquals(
            RoutingModelKind.TRANSCRIPTION,
            RoutingGroupKinds.manifestKind(model(kind = "chat", protocol = "transcription")),
        )
        assertEquals(
            RoutingModelKind.IMAGE,
            RoutingGroupKinds.manifestKind(model(kind = "speech", protocol = "images")),
        )
        assertEquals(
            RoutingModelKind.IMAGE,
            RoutingGroupKinds.manifestKind(model(kind = "chat", protocol = "images_edits")),
        )
        assertEquals(
            RoutingModelKind.EMBEDDING,
            RoutingGroupKinds.manifestKind(model(kind = null, protocol = "embeddings")),
        )
        assertEquals(
            RoutingModelKind.RERANK,
            RoutingGroupKinds.manifestKind(model(kind = null, protocol = "rerank")),
        )
        assertEquals(
            RoutingModelKind.DECISION,
            RoutingGroupKinds.manifestKind(model(kind = null, protocol = "systemone")),
        )
    }

    @Test
    fun manifestKindKeepsDeclaredKindForChatAndUnknownProtocols() {
        // 对话协议不改写：条目自带 kind 原样保留
        assertEquals(
            RoutingModelKind.CHAT,
            RoutingGroupKinds.manifestKind(model(kind = "chat", protocol = "chat_completions")),
        )
        assertEquals(
            RoutingModelKind.CHAT,
            RoutingGroupKinds.manifestKind(model(kind = "chat", protocol = "responses")),
        )
        assertEquals(
            RoutingModelKind.CHAT,
            RoutingGroupKinds.manifestKind(model(kind = "chat", protocol = "anthropic")),
        )
        assertEquals(
            RoutingModelKind.CHAT,
            RoutingGroupKinds.manifestKind(model(kind = "chat", protocol = "gemini")),
        )
        // 协议缺省/未知：回落到条目声明
        assertEquals(
            RoutingModelKind.CHAT,
            RoutingGroupKinds.manifestKind(model(kind = "chat", protocol = "some-future-protocol")),
        )
        assertEquals(
            RoutingModelKind.SPEECH,
            RoutingGroupKinds.manifestKind(model(kind = "SPEECH", protocol = "chat_completions")),
        )
        assertEquals(
            RoutingModelKind.TRANSCRIPTION,
            RoutingGroupKinds.manifestKind(model(type = "Transcription", protocol = "chat_completions")),
        )
        // 大小写不精确的协议不触发改写
        assertEquals(
            RoutingModelKind.CHAT,
            RoutingGroupKinds.manifestKind(model(kind = "chat", protocol = "TTS")),
        )
    }

    @Test
    fun manifestKindKeepsUnknownOrMissingKind() {
        assertNull(RoutingGroupKinds.manifestKind(model(kind = null, type = null, protocol = "chat_completions")))
        assertNull(RoutingGroupKinds.manifestKind(model(kind = "mystery", protocol = null)))
        assertNull(RoutingGroupKinds.manifestKind(model(kind = " speech ", protocol = null)))
        // 缺协议、缺 kind：上游保留「没有 kind」的条目
        assertNull(RoutingGroupKinds.manifestKind(model(id = "plain-model")))
    }

    @Test
    fun resolvedKindOverridesPureRules() {
        // 调用方预算的最终种类优先于协议/声明
        val forcedSpeech = model(kind = "chat", protocol = "chat_completions", resolvedKind = RoutingModelKind.SPEECH)
        assertEquals(RoutingModelKind.SPEECH, RoutingGroupKinds.manifestKind(forcedSpeech))
        assertTrue(RoutingGroupKinds.isSpeechModel(forcedSpeech))
        assertFalse(RoutingGroupKinds.isTranscriptionModel(forcedSpeech))

        val forcedTranscription = model(kind = "chat", protocol = "chat_completions", resolvedKind = RoutingModelKind.TRANSCRIPTION)
        assertEquals(RoutingModelKind.TRANSCRIPTION, RoutingGroupKinds.manifestKind(forcedTranscription))
        assertTrue(RoutingGroupKinds.isTranscriptionModel(forcedTranscription))
        assertFalse(RoutingGroupKinds.isSpeechModel(forcedTranscription))

        // 反向：声明为 speech 但调用方判定最终是普通对话
        val forcedChat = model(kind = "speech", protocol = "tts", resolvedKind = RoutingModelKind.CHAT)
        assertEquals(RoutingModelKind.CHAT, RoutingGroupKinds.manifestKind(forcedChat))
        assertFalse(RoutingGroupKinds.isSpeechModel(forcedChat))
        assertFalse(RoutingGroupKinds.isTranscriptionModel(forcedChat))
    }

    // ── 3. speech / transcription 模型判定（speech.rs:16-25 / transcription.rs:16-25） ────────

    @Test
    fun isSpeechModelMatchesKindOrTypeOrProtocol() {
        assertTrue(RoutingGroupKinds.isSpeechModel(model(kind = "speech")))
        assertTrue(RoutingGroupKinds.isSpeechModel(model(kind = "SPEECH")))
        assertTrue(RoutingGroupKinds.isSpeechModel(model(kind = "Speech")))
        assertTrue(RoutingGroupKinds.isSpeechModel(model(type = "speech")))
        // kind 存在且不是 speech 时，type=speech 不生效（kind.or(type)）
        assertFalse(RoutingGroupKinds.isSpeechModel(model(kind = "chat", type = "speech")))
        // 协议分支：条目没有声明 speech，但协议是 tts / gemini_tts
        assertTrue(RoutingGroupKinds.isSpeechModel(model(kind = "chat", protocol = "tts")))
        assertTrue(RoutingGroupKinds.isSpeechModel(model(protocol = "gemini_tts")))
        assertTrue(RoutingGroupKinds.isSpeechModel(model(kind = null, protocol = "tts")))
        // 协议大小写不精确 → 不算
        assertFalse(RoutingGroupKinds.isSpeechModel(model(kind = "chat", protocol = "TTS")))
        assertFalse(RoutingGroupKinds.isSpeechModel(model(kind = "chat", protocol = "chat_completions")))
        assertFalse(RoutingGroupKinds.isSpeechModel(model()))
    }

    @Test
    fun isTranscriptionModelMatchesKindOrTypeOrProtocol() {
        assertTrue(RoutingGroupKinds.isTranscriptionModel(model(kind = "transcription")))
        assertTrue(RoutingGroupKinds.isTranscriptionModel(model(kind = "TRANSCRIPTION")))
        assertTrue(RoutingGroupKinds.isTranscriptionModel(model(type = "Transcription")))
        assertFalse(RoutingGroupKinds.isTranscriptionModel(model(kind = "chat", type = "transcription")))
        assertTrue(RoutingGroupKinds.isTranscriptionModel(model(kind = "chat", protocol = "transcription")))
        assertTrue(RoutingGroupKinds.isTranscriptionModel(model(protocol = "transcription")))
        assertFalse(RoutingGroupKinds.isTranscriptionModel(model(kind = "chat", protocol = "Transcription")))
        assertFalse(RoutingGroupKinds.isTranscriptionModel(model(kind = "chat", protocol = "chat_completions")))
        assertFalse(RoutingGroupKinds.isTranscriptionModel(model()))
    }

    @Test
    fun speechAndTranscriptionModelsDoNotCrossMatch() {
        assertFalse(RoutingGroupKinds.isSpeechModel(model(kind = "transcription")))
        assertFalse(RoutingGroupKinds.isSpeechModel(model(protocol = "transcription")))
        assertFalse(RoutingGroupKinds.isTranscriptionModel(model(kind = "speech")))
        assertFalse(RoutingGroupKinds.isTranscriptionModel(model(protocol = "tts")))
        assertFalse(RoutingGroupKinds.isTranscriptionModel(model(protocol = "gemini_tts")))
    }

    // ── 4. 路由组归属与 choices 过滤（routing_groups.rs:539-544 / :102-135） ────────────────────

    @Test
    fun isChatModelExcludesOnlyFourNonChatKinds() {
        assertFalse(RoutingGroupKinds.isChatModel(RoutingModelKind.IMAGE))
        assertFalse(RoutingGroupKinds.isChatModel(RoutingModelKind.EMBEDDING))
        assertFalse(RoutingGroupKinds.isChatModel(RoutingModelKind.RERANK))
        assertFalse(RoutingGroupKinds.isChatModel(RoutingModelKind.DECISION))
        assertTrue(RoutingGroupKinds.isChatModel(RoutingModelKind.CHAT))
        assertTrue(RoutingGroupKinds.isChatModel(null))
        // 上游字面怪癖：is_chat_model()（:539-544）不排除 speech / transcription
        assertTrue(RoutingGroupKinds.isChatModel(RoutingModelKind.SPEECH))
        assertTrue(RoutingGroupKinds.isChatModel(RoutingModelKind.TRANSCRIPTION))
    }

    @Test
    fun isChoiceEligibleExcludesAllSixNonChatKinds() {
        assertFalse(RoutingGroupKinds.isChoiceEligible(RoutingModelKind.IMAGE))
        assertFalse(RoutingGroupKinds.isChoiceEligible(RoutingModelKind.EMBEDDING))
        assertFalse(RoutingGroupKinds.isChoiceEligible(RoutingModelKind.RERANK))
        assertFalse(RoutingGroupKinds.isChoiceEligible(RoutingModelKind.DECISION))
        assertFalse(RoutingGroupKinds.isChoiceEligible(RoutingModelKind.SPEECH))
        assertFalse(RoutingGroupKinds.isChoiceEligible(RoutingModelKind.TRANSCRIPTION))
        assertTrue(RoutingGroupKinds.isChoiceEligible(RoutingModelKind.CHAT))
        assertTrue(RoutingGroupKinds.isChoiceEligible(null))
    }

    @Test
    fun choicesExcludesSpeechModels() {
        // routing_groups.rs:121 speech::model_is_speech(&item) → continue
        val result = RoutingGroupKinds.choices(
            listOf(
                provider(
                    id = "custom-p1",
                    models = listOf(
                        model(id = "tts-1", kind = "chat", protocol = "tts"),
                        model(id = "gemini-tts", protocol = "gemini_tts"),
                        model(id = "speech-kind", kind = "speech", protocol = "chat_completions"),
                        model(id = "speech-type", type = "SPEECH", protocol = "chat_completions"),
                        model(id = "gpt-4", kind = "chat", protocol = "chat_completions"),
                    ),
                ),
            ),
        )
        assertEquals(listOf("gpt-4"), result.map { it.model })
    }

    @Test
    fun choicesExcludesTranscriptionModels() {
        // routing_groups.rs:122 transcription::model_is_transcription(&item) → continue
        val result = RoutingGroupKinds.choices(
            listOf(
                provider(
                    id = "custom-p2",
                    models = listOf(
                        model(id = "whisper-1", kind = "chat", protocol = "transcription"),
                        model(id = "asr-kind", kind = "transcription", protocol = "chat_completions"),
                        model(id = "asr-type", type = "transcription", protocol = null),
                        model(id = "cli-model", kind = "chat", protocol = "chat_completions"),
                    ),
                ),
            ),
        )
        assertEquals(listOf("cli-model"), result.map { it.model })
    }

    @Test
    fun choicesRetainsOrdinaryChatAndMissingKind() {
        // 普通对话模型（声明 chat / 对话协议）与「没有 kind 字段」的模型都保留
        val result = RoutingGroupKinds.choices(
            listOf(
                provider(
                    id = "p",
                    models = listOf(
                        model(id = "chat-declared", kind = "chat", protocol = "chat_completions"),
                        model(id = "responses-model", kind = "chat", protocol = "responses"),
                        model(id = "anthropic-model", kind = "chat", protocol = "anthropic"),
                        model(id = "gemini-model", kind = "chat", protocol = "gemini"),
                        model(id = "protocol-only", protocol = "chat_completions"),
                        model(id = "missing-kind"),
                        model(id = "unknown-kind", kind = "mystery"),
                    ),
                ),
            ),
        )
        assertEquals(
            listOf(
                "chat-declared", "responses-model", "anthropic-model", "gemini-model",
                "protocol-only", "missing-kind", "unknown-kind",
            ),
            result.map { it.model },
        )
        assertEquals(RoutingModelKind.CHAT, result[0].kind)
        assertNull(result[4].kind)
        assertNull(result[5].kind)
        assertNull(result[6].kind)
    }

    @Test
    fun choicesExcludesOtherFourNonChatKinds() {
        // 同一条 else-if 链上的 image / embedding / rerank / decision（:63-82）在 choices() 同样排除
        val result = RoutingGroupKinds.choices(
            listOf(
                provider(
                    id = "p",
                    models = listOf(
                        model(id = "img", kind = "chat", protocol = "images"),
                        model(id = "img-edit", kind = "chat", protocol = "images_edits"),
                        model(id = "emb", kind = "chat", protocol = "embeddings"),
                        model(id = "rr", kind = "chat", protocol = "rerank"),
                        model(id = "dec", kind = "chat", protocol = "decisions"),
                        model(id = "sysone", kind = "chat", protocol = "systemone"),
                        model(id = "img-kind", kind = "image", protocol = "chat_completions"),
                        model(id = "keep", kind = "chat", protocol = "chat_completions"),
                    ),
                ),
            ),
        )
        assertEquals(listOf("keep"), result.map { it.model })
    }

    @Test
    fun choicesHonorsResolvedKindOverride() {
        val result = RoutingGroupKinds.choices(
            listOf(
                provider(
                    id = "p",
                    models = listOf(
                        // 协议是 chat_completions，但调用方按完整判定算出来是 transcription → 排除
                        model(id = "forced-asr", kind = "chat", protocol = "chat_completions", resolvedKind = RoutingModelKind.TRANSCRIPTION),
                        // 声明 speech，但调用方判定最终是 handler → 保留
                        model(id = "forced-chat", kind = "speech", protocol = "tts", resolvedKind = RoutingModelKind.CHAT),
                    ),
                ),
            ),
        )
        assertEquals(listOf("forced-chat"), result.map { it.model })
    }

    @Test
    fun choicesDedupesModelIdCaseInsensitiveWithinProviderKeepingFirst() {
        // :118 `!seen.insert(model.to_ascii_lowercase())` → 同提供商内先出现者保留
        val result = RoutingGroupKinds.choices(
            listOf(
                provider(
                    id = "p",
                    models = listOf(
                        model(id = "GPT-4", name = "first", kind = "chat"),
                        model(id = "gpt-4", name = "second", kind = "chat"),
                        model(id = "Gpt-4", name = "third", kind = "chat"),
                        model(id = "claude", kind = "chat"),
                    ),
                ),
            ),
        )
        assertEquals(listOf("GPT-4", "claude"), result.map { it.model })
        assertEquals("first", result[0].name)
    }

    @Test
    fun choicesSkipsEmptyModelId() {
        val result = RoutingGroupKinds.choices(
            listOf(
                provider(
                    id = "p",
                    models = listOf(
                        model(id = "", kind = "chat"),
                        model(id = "ok", kind = "chat"),
                        model(id = "", kind = "chat"),
                    ),
                ),
            ),
        )
        assertEquals(listOf("ok"), result.map { it.model })
    }

    @Test
    fun choicesKeepsSameModelIdAcrossProviders() {
        // 去重只在「同一提供商内」，跨提供商的同名模型各自保留
        val result = RoutingGroupKinds.choices(
            listOf(
                provider(id = "p1", models = listOf(model(id = "gpt-4", kind = "chat"))),
                provider(id = "p2", models = listOf(model(id = "gpt-4", kind = "chat"))),
            ),
        )
        assertEquals(listOf("p1", "p2"), result.map { it.provider })
        assertEquals(listOf("gpt-4", "gpt-4"), result.map { it.model })
    }

    @Test
    fun choicesSortsProviderIdsAndDedupesProviderEntries() {
        // :108 `ids.sort(); ids.dedup();` → 结果按提供商 id 字典序；重复的提供商条目只保留第一条
        val result = RoutingGroupKinds.choices(
            listOf(
                provider(id = "zeta", models = listOf(model(id = "z-chat", kind = "chat"))),
                provider(id = "alpha", models = listOf(model(id = "a-chat", kind = "chat"))),
                provider(id = "zeta", models = listOf(model(id = "z-second", kind = "chat"))),
                provider(id = "Beta", models = listOf(model(id = "b-chat", kind = "chat"))),
            ),
        )
        // ASCII 字典序：'B'(66) < 'a'(97) < 'z'(122)
        assertEquals(listOf("Beta", "alpha", "zeta"), result.map { it.provider })
        assertEquals(listOf("b-chat", "a-chat", "z-chat"), result.map { it.model })
    }

    @Test
    fun choicesSkipsInvisibleProviders() {
        // :111 `if !account_visible(&provider) { continue; }`
        val result = RoutingGroupKinds.choices(
            listOf(
                provider(id = "hidden", visible = false, models = listOf(model(id = "h-chat", kind = "chat"))),
                provider(id = "shown", visible = true, models = listOf(model(id = "s-chat", kind = "chat"))),
            ),
        )
        assertEquals(listOf("shown"), result.map { it.provider })
    }

    @Test
    fun choicesCarriesMetadataAndNameFallback() {
        // :129-131 result 项字段：provider / providerLabel / model / name / enabled / accountCount
        val result = RoutingGroupKinds.choices(
            listOf(
                provider(
                    id = "custom-p",
                    label = "自定义站",
                    accountCount = 3,
                    models = listOf(
                        model(id = "no-name", kind = "chat"),
                        model(id = "named", name = "Nice Name", kind = "chat"),
                        // name 字段显式为 ""：上游 unwrap_or 不会回落（Some("")）
                        model(id = "empty-name", name = "", kind = "chat"),
                        // 禁用模型仍列出，只是 enabled = false
                        model(id = "disabled", name = "Off", kind = "chat", enabled = false),
                        model(id = "upper", kind = "CHAT"),
                    ),
                ),
            ),
        )
        assertEquals(listOf("no-name", "named", "empty-name", "disabled", "upper"), result.map { it.model })

        val noName = result[0]
        assertEquals("custom-p", noName.provider)
        assertEquals("自定义站", noName.providerLabel)
        assertEquals("no-name", noName.name)
        assertEquals(3, noName.accountCount)
        assertEquals(true, noName.enabled)
        assertEquals(RoutingModelKind.CHAT, noName.kind)
        assertEquals("Nice Name", result[1].name)
        assertEquals("", result[2].name)
        assertEquals(false, result[3].enabled)
        assertEquals("Off", result[3].name)
        assertEquals(RoutingModelKind.CHAT, result[4].kind)
    }

    @Test
    fun choicesOfEmptyOrModellessProvidersIsEmpty() {
        assertTrue(RoutingGroupKinds.choices(emptyList()).isEmpty())
        assertTrue(RoutingGroupKinds.choices(listOf(provider(id = "p", models = emptyList()))).isEmpty())
    }

    // ── 5. 路由组成员校验（routing_groups.rs:287-298 / :400-423） ──────────────────────────────

    @Test
    fun memberRejectionRejectsOnlyFourKindsWithUpstreamText() {
        assertEquals("对话路由组不能加入生图模型", RoutingGroupKinds.memberRejection(RoutingModelKind.IMAGE))
        assertEquals("对话路由组不能加入嵌入模型", RoutingGroupKinds.memberRejection(RoutingModelKind.EMBEDDING))
        assertEquals("对话路由组不能加入重排模型", RoutingGroupKinds.memberRejection(RoutingModelKind.RERANK))
        assertEquals("对话路由组不能加入决策模型", RoutingGroupKinds.memberRejection(RoutingModelKind.DECISION))
    }

    @Test
    fun memberRejectionDoesNotRejectSpeechOrTranscriptionOrChat() {
        // 上游 validate_members()（:404-407）字面只拦 image / embedding / rerank / decision
        assertNull(RoutingGroupKinds.memberRejection(RoutingModelKind.CHAT))
        assertNull(RoutingGroupKinds.memberRejection(RoutingModelKind.SPEECH))
        assertNull(RoutingGroupKinds.memberRejection(RoutingModelKind.TRANSCRIPTION))
        assertNull(RoutingGroupKinds.memberRejection(null))
    }

    @Test
    fun memberBlockReasonRejectsOnlyFourKindsWithUpstreamText() {
        assertEquals("生图模型不能用于对话路由", RoutingGroupKinds.memberBlockReason(RoutingModelKind.IMAGE))
        assertEquals("嵌入模型不能用于对话路由", RoutingGroupKinds.memberBlockReason(RoutingModelKind.EMBEDDING))
        assertEquals("重排模型不能用于对话路由", RoutingGroupKinds.memberBlockReason(RoutingModelKind.RERANK))
        assertEquals("决策模型不能用于对话路由", RoutingGroupKinds.memberBlockReason(RoutingModelKind.DECISION))
        assertNull(RoutingGroupKinds.memberBlockReason(RoutingModelKind.CHAT))
        assertNull(RoutingGroupKinds.memberBlockReason(RoutingModelKind.SPEECH))
        assertNull(RoutingGroupKinds.memberBlockReason(RoutingModelKind.TRANSCRIPTION))
        assertNull(RoutingGroupKinds.memberBlockReason(null))
    }

    // ── 6. 入口阶段：路由组 × 请求形态（pipeline.rs:178-213 / :368-377 / dispatch.rs:51-57） ──────

    @Test
    fun groupBlockMessageMatchesUpstreamForAllSevenRequestKinds() {
        // pipeline.rs:372-377 与 dispatch.rs:52-57 同文
        assertNull(RoutingGroupKinds.groupBlockMessage(RoutingRequestKind.CHAT))
        assertEquals("对话路由组不能用于图片生成", RoutingGroupKinds.groupBlockMessage(RoutingRequestKind.IMAGE))
        assertEquals("对话路由组不能用于嵌入向量请求", RoutingGroupKinds.groupBlockMessage(RoutingRequestKind.EMBEDDING))
        assertEquals("对话路由组不能用于重排请求", RoutingGroupKinds.groupBlockMessage(RoutingRequestKind.RERANK))
        assertEquals("对话路由组不能用于决策评估请求", RoutingGroupKinds.groupBlockMessage(RoutingRequestKind.DECISION))
        assertEquals("对话路由组不能用于语音合成请求", RoutingGroupKinds.groupBlockMessage(RoutingRequestKind.SPEECH))
        // 任务点名的规则：对话路由组不能用于语音转写
        assertEquals("对话路由组不能用于语音转写请求", RoutingGroupKinds.groupBlockMessage(RoutingRequestKind.TRANSCRIPTION))
    }

    @Test
    fun requestKindsMatchUpstreamResolveKindOrder() {
        assertEquals(
            listOf("CHAT", "IMAGE", "EMBEDDING", "RERANK", "DECISION", "SPEECH", "TRANSCRIPTION"),
            RoutingRequestKind.values().map { it.name },
        )
    }

    @Test
    fun groupLookupChatUsesModelRulesUnlessProviderPrefixed() {
        // pipeline.rs:195-202：Chat 默认 group_for_model；命中供应商前缀时只做精确匹配
        assertEquals(RoutingGroupLookup.MODEL, RoutingGroupKinds.groupLookup(RoutingRequestKind.CHAT))
        assertEquals(RoutingGroupLookup.MODEL, RoutingGroupKinds.groupLookup(RoutingRequestKind.CHAT, providerPrefixed = false))
        assertEquals(RoutingGroupLookup.EXACT_MODEL, RoutingGroupKinds.groupLookup(RoutingRequestKind.CHAT, providerPrefixed = true))
    }

    @Test
    fun groupLookupNonChatAlwaysUsesExactModel() {
        // pipeline.rs:204-211：其余六种一律 group_for_exact_model，与有无前缀无关
        for (kind in RoutingRequestKind.values()) {
            if (kind == RoutingRequestKind.CHAT) continue
            assertEquals("kind=$kind (plain)", RoutingGroupLookup.EXACT_MODEL, RoutingGroupKinds.groupLookup(kind))
            assertEquals("kind=$kind (prefixed)", RoutingGroupLookup.EXACT_MODEL, RoutingGroupKinds.groupLookup(kind, providerPrefixed = true))
        }
    }

    // ── 7. 入口阶段：缺 model / 超长名（pipeline.rs:284-307、record.rs:53） ──────────────────────

    @Test
    fun missingModelMessageMatchesUpstream() {
        // pipeline.rs:293-307（顺序：Embedding / Rerank / Decision / Speech / Transcription）
        assertNull(RoutingGroupKinds.missingModelMessage(RoutingRequestKind.CHAT))
        assertNull(RoutingGroupKinds.missingModelMessage(RoutingRequestKind.IMAGE))
        assertEquals("嵌入请求必须指定 model", RoutingGroupKinds.missingModelMessage(RoutingRequestKind.EMBEDDING))
        assertEquals("重排请求必须指定 model", RoutingGroupKinds.missingModelMessage(RoutingRequestKind.RERANK))
        assertEquals("决策请求必须指定 model", RoutingGroupKinds.missingModelMessage(RoutingRequestKind.DECISION))
        assertEquals("语音合成请求必须指定 model", RoutingGroupKinds.missingModelMessage(RoutingRequestKind.SPEECH))
        assertEquals("语音转写请求必须指定 model", RoutingGroupKinds.missingModelMessage(RoutingRequestKind.TRANSCRIPTION))
    }

    @Test
    fun modelLengthRejectionCountsUnicodeCodePoints() {
        assertEquals(256, RoutingGroupKinds.MAX_MODEL_CHARS)
        // 恰好 256 个 ASCII 字符：放行
        assertNull(RoutingGroupKinds.modelLengthRejection("a".repeat(256)))
        // 257 个：400，文案不回显模型名
        assertEquals("模型名过长：最多 256 个字符", RoutingGroupKinds.modelLengthRejection("a".repeat(257)))
        // Rust chars().count() 按 Unicode 码点：256 个 emoji（UTF-16 长度 512）放行，257 个才报错
        assertNull(RoutingGroupKinds.modelLengthRejection("\uD83D\uDE00".repeat(256)))
        assertEquals("模型名过长：最多 256 个字符", RoutingGroupKinds.modelLengthRejection("\uD83D\uDE00".repeat(257)))
        // 空模型名不在这里判（交给缺 model 分支）
        assertNull(RoutingGroupKinds.modelLengthRejection(""))
    }

    // ── 8. 入口阶段：请求形态 × 模型种类（pipeline.rs:499-573） ────────────────────────────────

    @Test
    fun chatEndpointRejectsWhenAllProvidersAreSpeechOnly() {
        // pipeline.rs:499-509 → tts_endpoint_required
        assertChoiceError(
            RoutingEndpointError(
                code = "tts_endpoint_required",
                message = "模型 'tts-1' 是语音合成模型，请使用 POST /v1/audio/speech",
            ),
            RoutingGroupKinds.endpointMismatch(
                RoutingRequestKind.CHAT,
                "tts-1",
                listOf(RoutingModelKind.SPEECH, RoutingModelKind.SPEECH),
            ),
        )
        // 单提供商同样成立
        assertChoiceError(
            RoutingEndpointError(
                code = "tts_endpoint_required",
                message = "模型 'tts-1' 是语音合成模型，请使用 POST /v1/audio/speech",
            ),
            RoutingGroupKinds.endpointMismatch(RoutingRequestKind.CHAT, "tts-1", listOf(RoutingModelKind.SPEECH)),
        )
    }

    @Test
    fun chatEndpointRejectsWhenAllProvidersAreTranscriptionOnly() {
        // pipeline.rs:510-520 → transcription_endpoint_required
        assertChoiceError(
            RoutingEndpointError(
                code = "transcription_endpoint_required",
                message = "模型 'whisper-1' 是语音转写模型，请使用 POST /v1/audio/transcriptions",
            ),
            RoutingGroupKinds.endpointMismatch(
                RoutingRequestKind.CHAT,
                "whisper-1",
                listOf(RoutingModelKind.TRANSCRIPTION),
            ),
        )
    }

    @Test
    fun chatEndpointAllowsMixedOrNonAudioProviders() {
        // 不是「全部提供商」都 speech/transcription → 不报音频端点错误
        assertNull(
            RoutingGroupKinds.endpointMismatch(
                RoutingRequestKind.CHAT,
                "m",
                listOf(RoutingModelKind.SPEECH, RoutingModelKind.TRANSCRIPTION),
            ),
        )
        assertNull(
            RoutingGroupKinds.endpointMismatch(
                RoutingRequestKind.CHAT,
                "m",
                listOf(RoutingModelKind.SPEECH, null),
            ),
        )
        assertNull(
            RoutingGroupKinds.endpointMismatch(
                RoutingRequestKind.CHAT,
                "m",
                listOf(RoutingModelKind.SPEECH, RoutingModelKind.CHAT),
            ),
        )
        // 纯对话模型、图片模型等不归本函数管（其他分支由各自移植件负责）
        assertNull(
            RoutingGroupKinds.endpointMismatch(RoutingRequestKind.CHAT, "gpt-4", listOf(RoutingModelKind.CHAT)),
        )
        assertNull(
            RoutingGroupKinds.endpointMismatch(RoutingRequestKind.CHAT, "img", listOf(RoutingModelKind.IMAGE)),
        )
        // 空提供商集合：上游 `!providers.is_empty()` 门 → 不判定
        assertNull(RoutingGroupKinds.endpointMismatch(RoutingRequestKind.CHAT, "tts-1", emptyList()))
    }

    @Test
    fun speechEndpointAllowsWhenAnyProviderIsSpeech() {
        assertNull(
            RoutingGroupKinds.endpointMismatch(RoutingRequestKind.SPEECH, "tts-1", listOf(RoutingModelKind.SPEECH)),
        )
        assertNull(
            RoutingGroupKinds.endpointMismatch(
                RoutingRequestKind.SPEECH,
                "tts-1",
                listOf(null, RoutingModelKind.SPEECH, RoutingModelKind.TRANSCRIPTION),
            ),
        )
        // 空集合不判定
        assertNull(RoutingGroupKinds.endpointMismatch(RoutingRequestKind.SPEECH, "tts-1", emptyList()))
    }

    @Test
    fun speechEndpointPrecedenceImageEmbeddingRerankTranscriptionThenFallback() {
        // pipeline.rs:527-546：全部 image → 全部 embedding → 全部 rerank → 全部 transcription → 兜底
        assertChoiceError(
            RoutingEndpointError(
                code = "tts_not_supported",
                message = "模型 'm-1' 是图片模型，请使用 POST /v1/images/generations 或 POST /v1/images/edits",
            ),
            RoutingGroupKinds.endpointMismatch(
                RoutingRequestKind.SPEECH,
                "m-1",
                listOf(RoutingModelKind.IMAGE, RoutingModelKind.IMAGE),
            ),
        )
        assertChoiceError(
            RoutingEndpointError(
                code = "tts_not_supported",
                message = "模型 'm-1' 是嵌入模型，请使用 POST /v1/embeddings",
            ),
            RoutingGroupKinds.endpointMismatch(RoutingRequestKind.SPEECH, "m-1", listOf(RoutingModelKind.EMBEDDING)),
        )
        assertChoiceError(
            RoutingEndpointError(
                code = "tts_not_supported",
                message = "模型 'm-1' 是重排模型，请使用 POST /v1/rerank",
            ),
            RoutingGroupKinds.endpointMismatch(RoutingRequestKind.SPEECH, "m-1", listOf(RoutingModelKind.RERANK)),
        )
        assertChoiceError(
            RoutingEndpointError(
                code = "tts_not_supported",
                message = "模型 'm-1' 是语音转写模型，请使用 POST /v1/audio/transcriptions",
            ),
            RoutingGroupKinds.endpointMismatch(RoutingRequestKind.SPEECH, "m-1", listOf(RoutingModelKind.TRANSCRIPTION)),
        )
        // 混合（不是「全部」同一类）→ 兜底文案
        assertChoiceError(
            RoutingEndpointError(
                code = "tts_not_supported",
                message = "模型 'm-1' 不是语音合成模型，请使用对话接口或在模型管理中将其协议调整为 Speech",
            ),
            RoutingGroupKinds.endpointMismatch(
                RoutingRequestKind.SPEECH,
                "m-1",
                listOf(RoutingModelKind.IMAGE, RoutingModelKind.EMBEDDING),
            ),
        )
    }

    @Test
    fun speechEndpointFallsBackForChatOrUnclassifiedProviders() {
        assertChoiceError(
            RoutingEndpointError(
                code = "tts_not_supported",
                message = "模型 'gpt-4' 不是语音合成模型，请使用对话接口或在模型管理中将其协议调整为 Speech",
            ),
            RoutingGroupKinds.endpointMismatch(RoutingRequestKind.SPEECH, "gpt-4", listOf(RoutingModelKind.CHAT)),
        )
        assertChoiceError(
            RoutingEndpointError(
                code = "tts_not_supported",
                message = "模型 'x' 不是语音合成模型，请使用对话接口或在模型管理中将其协议调整为 Speech",
            ),
            RoutingGroupKinds.endpointMismatch(
                RoutingRequestKind.SPEECH,
                "x",
                listOf(null, RoutingModelKind.CHAT),
            ),
        )
    }

    @Test
    fun transcriptionEndpointAllowsWhenAnyProviderIsTranscription() {
        assertNull(
            RoutingGroupKinds.endpointMismatch(RoutingRequestKind.TRANSCRIPTION, "whisper-1", listOf(RoutingModelKind.TRANSCRIPTION)),
        )
        assertNull(
            RoutingGroupKinds.endpointMismatch(
                RoutingRequestKind.TRANSCRIPTION,
                "whisper-1",
                listOf(RoutingModelKind.SPEECH, RoutingModelKind.TRANSCRIPTION),
            ),
        )
        assertNull(RoutingGroupKinds.endpointMismatch(RoutingRequestKind.TRANSCRIPTION, "whisper-1", emptyList()))
    }

    @Test
    fun transcriptionEndpointPrecedenceImageEmbeddingRerankSpeechThenFallback() {
        // pipeline.rs:554-572：全部 image → 全部 embedding → 全部 rerank → 全部 speech → 兜底
        assertChoiceError(
            RoutingEndpointError(
                code = "transcription_not_supported",
                message = "模型 'm-2' 是图片模型，请使用 POST /v1/images/generations 或 POST /v1/images/edits",
            ),
            RoutingGroupKinds.endpointMismatch(RoutingRequestKind.TRANSCRIPTION, "m-2", listOf(RoutingModelKind.IMAGE)),
        )
        assertChoiceError(
            RoutingEndpointError(
                code = "transcription_not_supported",
                message = "模型 'm-2' 是嵌入模型，请使用 POST /v1/embeddings",
            ),
            RoutingGroupKinds.endpointMismatch(RoutingRequestKind.TRANSCRIPTION, "m-2", listOf(RoutingModelKind.EMBEDDING)),
        )
        assertChoiceError(
            RoutingEndpointError(
                code = "transcription_not_supported",
                message = "模型 'm-2' 是重排模型，请使用 POST /v1/rerank",
            ),
            RoutingGroupKinds.endpointMismatch(RoutingRequestKind.TRANSCRIPTION, "m-2", listOf(RoutingModelKind.RERANK)),
        )
        assertChoiceError(
            RoutingEndpointError(
                code = "transcription_not_supported",
                message = "模型 'm-2' 是语音合成模型，请使用 POST /v1/audio/speech",
            ),
            RoutingGroupKinds.endpointMismatch(RoutingRequestKind.TRANSCRIPTION, "m-2", listOf(RoutingModelKind.SPEECH)),
        )
        // 混合（image + speech）→ 兜底文案
        assertChoiceError(
            RoutingEndpointError(
                code = "transcription_not_supported",
                message = "模型 'm-2' 不是语音转写模型，请使用对话接口或在模型管理中将其协议调整为 Transcription",
            ),
            RoutingGroupKinds.endpointMismatch(
                RoutingRequestKind.TRANSCRIPTION,
                "m-2",
                listOf(RoutingModelKind.IMAGE, RoutingModelKind.SPEECH),
            ),
        )
    }

    @Test
    fun transcriptionEndpointFallsBackForChatOrUnclassifiedProviders() {
        assertChoiceError(
            RoutingEndpointError(
                code = "transcription_not_supported",
                message = "模型 'gpt-4' 不是语音转写模型，请使用对话接口或在模型管理中将其协议调整为 Transcription",
            ),
            RoutingGroupKinds.endpointMismatch(RoutingRequestKind.TRANSCRIPTION, "gpt-4", listOf(RoutingModelKind.CHAT)),
        )
        assertChoiceError(
            RoutingEndpointError(
                code = "transcription_not_supported",
                message = "模型 'y' 不是语音转写模型，请使用对话接口或在模型管理中将其协议调整为 Transcription",
            ),
            RoutingGroupKinds.endpointMismatch(
                RoutingRequestKind.TRANSCRIPTION,
                "y",
                listOf(null, RoutingModelKind.CHAT),
            ),
        )
    }

    @Test
    fun endpointMismatchLeavesNonAudioRequestKindsToTheirOwnModules() {
        // 本模块只移植 speech / transcription 分支；image / embedding / rerank / decision 返回 null
        for (kind in listOf(
            RoutingRequestKind.IMAGE,
            RoutingRequestKind.EMBEDDING,
            RoutingRequestKind.RERANK,
            RoutingRequestKind.DECISION,
        )) {
            assertNull(
                "kind=$kind",
                RoutingGroupKinds.endpointMismatch(kind, "m", listOf(RoutingModelKind.SPEECH)),
            )
        }
    }

    @Test
    fun endToEndSpeechModelIsExcludedFromChoicesButKeptInCatalogAsSpeech() {
        // 综合：同一份 manifest 条目先按协议解析成 speech，再进 choices 被排除，但 isSpeechModel 为真
        val tts = model(id = "tts-1", kind = "chat", protocol = "tts")
        assertTrue(RoutingGroupKinds.isSpeechModel(tts))
        assertEquals(RoutingModelKind.SPEECH, RoutingGroupKinds.manifestKind(tts))
        val result = RoutingGroupKinds.choices(listOf(provider(id = "custom-a", models = listOf(tts, model(id = "gpt-4o", kind = "chat")))))
        assertEquals(listOf("gpt-4o"), result.map { it.model })
    }
}
