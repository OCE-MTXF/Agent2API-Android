package com.agent2api.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pure-Kotlin port of upstream v3.7.6 `core/model_rules/mod.rs` value shapes, JSON codec and
 * read-only query helpers. `reasoning.rs` is intentionally NOT ported here: reasoning level
 * normalization reuses the existing [ReasoningRules.normalize].
 *
 * JSON field name: [ModelRulesCodec.KEY] ("modelRules"). All comparisons are ASCII
 * case-insensitive unless a comment says EXACT.
 */

/** ASCII-only case-insensitive equality, matching Rust `str::eq_ignore_ascii_case`. */
internal fun modelRuleAsciiEquals(a: String, b: String): Boolean {
    if (a.length != b.length) return false
    for (i in a.indices) {
        if (modelRuleAsciiLower(a[i]) != modelRuleAsciiLower(b[i])) return false
    }
    return true
}

internal fun modelRuleAsciiLower(c: Char): Char = if (c in 'A'..'Z') (c.code + 32).toChar() else c

/** Rust `char::is_whitespace` (Unicode White_Space). */
internal fun modelRuleIsRustWhitespace(c: Char): Boolean =
    c == ' ' || c in '\u0009'..'\u000D' || c == '\u0085' || c == '\u00A0' || c == '\u1680' ||
        c in '\u2000'..'\u200A' || c == '\u2028' || c == '\u2029' || c == '\u202F' || c == '\u205F' || c == '\u3000'

/** Rust `str::trim`. */
internal fun modelRuleRustTrim(value: String): String {
    var start = 0
    var end = value.length
    while (start < end && modelRuleIsRustWhitespace(value[start])) start++
    while (end > start && modelRuleIsRustWhitespace(value[end - 1])) end--
    return value.substring(start, end)
}

/** serde_json `Value::as_str`: only JSON strings. */
internal fun modelRuleTextOf(value: JsonElement?): String? =
    (value as? JsonPrimitive)?.takeIf { it.isString }?.content

/** serde_json `Value::as_bool`: only JSON booleans. */
internal fun modelRuleBoolOf(value: JsonElement?): Boolean? {
    val primitive = value as? JsonPrimitive ?: return null
    if (primitive.isString || primitive is JsonNull) return null
    return primitive.booleanOrNull
}

/** A string field that must be a non-empty JSON string after trimming; otherwise absent. */
internal fun modelRuleTrimmedText(value: JsonElement?): String? =
    modelRuleTextOf(value)?.let { modelRuleRustTrim(it) }?.takeIf { it.isNotEmpty() }

/** Optional `(reasoning, ownedBy, enabled)` patch used by binding mutations. */
sealed class ModelRuleFieldPatch<out T> {
    /** Leave the current value untouched. */
    data object Keep : ModelRuleFieldPatch<Nothing>()

    /** Replace the value; `null` clears it (where the field is nullable). */
    data class Replace<out T>(val value: T?) : ModelRuleFieldPatch<T>()
}

// ---------------------------------------------------------------------------
// Value shapes (mod.rs: Mapping, RuleEntry, CustomModel, CapabilityOverride)
// ---------------------------------------------------------------------------

/** A disabled entry: `provider == null` is the legacy global (all-provider) form. */
data class ModelRuleEntry(val provider: String?, val id: String) {
    fun matches(provider: String?, id: String): Boolean {
        if (!modelRuleAsciiEquals(this.id, id)) return false
        if (this.provider == null) return true
        return provider != null && modelRuleAsciiEquals(this.provider, provider)
    }
}

data class ModelRuleMapping(
    val alias: String,
    val target: String,
    val provider: String? = null,
    val reasoning: String? = null,
    val ownedBy: String? = null,
    val enabled: Boolean = true,
)

data class ModelRuleCustomModel(val provider: String, val id: String) {
    fun matches(provider: String, id: String): Boolean =
        modelRuleAsciiEquals(this.provider, provider) && modelRuleAsciiEquals(this.id, id)
}

data class ModelRuleCapabilityOverride(
    val provider: String,
    val id: String,
    val values: Map<String, JsonElement>,
) {
    fun matches(provider: String, id: String): Boolean =
        modelRuleAsciiEquals(this.provider, provider) && modelRuleAsciiEquals(this.id, id)
}

/** Read-only view over one immutable rule snapshot. */
interface ModelRulesState {
    val disabled: List<ModelRuleEntry>
    val mappings: List<ModelRuleMapping>
    val custom: List<ModelRuleCustomModel>
    val capabilities: List<ModelRuleCapabilityOverride>
    val seeded: List<String>
    val autoEnableNewModels: Boolean

    fun isDisabled(provider: String, id: String): Boolean = disabled.any { it.matches(provider, id) }

    /**
     * Provider-specific mapping first, then global; for default bindings (`alias == target`
     * EXACT) also accept a stored alias that only differs by case or maps the canonical target.
     */
    fun binding(provider: String?, alias: String, target: String): ModelRuleMapping? {
        val candidates = mappings.filter { it.alias == alias && modelRuleAsciiEquals(it.target, target) }
        candidates.firstOrNull { it.provider != null && provider != null && modelRuleAsciiEquals(it.provider, provider) }
            ?.let { return it }
        candidates.firstOrNull { it.provider == null }?.let { return it }
        if (alias != target) return null
        val defaultCandidates = mappings.filter {
            it.alias == it.target && modelRuleAsciiEquals(it.alias, alias) && modelRuleAsciiEquals(it.target, target)
        }
        defaultCandidates.firstOrNull { it.provider != null && provider != null && modelRuleAsciiEquals(it.provider, provider) }
            ?.let { return it }
        return defaultCandidates.firstOrNull { it.provider == null }
    }

    fun defaultEnabled(provider: String, id: String): Boolean =
        !isDisabled(provider, id) && (binding(provider, id, id)?.enabled ?: true)

    fun mappingsOf(model: String): List<ModelRuleMapping> =
        mappings.filter { it.enabled && modelRuleAsciiEquals(it.alias, model) }

    fun hasAlias(alias: String): Boolean = mappings.any { modelRuleAsciiEquals(it.alias, alias) }

    /** All mapping aliases targeting [target] for [provider] (global mappings included, enabled or not). */
    fun aliasesOf(provider: String, target: String): List<String> =
        mappings.filter {
            modelRuleAsciiEquals(it.target, target) && (it.provider == null || modelRuleAsciiEquals(it.provider, provider))
        }.map { it.alias }

    /** Enabled aliases pointing at [target] in any provider, deduped ASCII-case-insensitively (first casing wins). */
    fun aliasesOfAny(target: String): List<String> {
        val result = ArrayList<String>()
        for (mapping in mappings) {
            if (!mapping.enabled || !modelRuleAsciiEquals(mapping.target, target)) continue
            if (result.none { modelRuleAsciiEquals(it, mapping.alias) }) result.add(mapping.alias)
        }
        return result
    }

    /**
     * Catalog auto-enable bookkeeping. `provider:id` matches for any provider; the legacy bare-id
     * form matches only for the EXACT provider ids `workbuddy` and `raccoon`.
     */
    fun isSeeded(provider: String, id: String): Boolean {
        if (seeded.any { modelRuleAsciiEquals(it, "$provider:$id") }) return true
        if (provider != "workbuddy" && provider != "raccoon") return false
        return seeded.any { modelRuleAsciiEquals(it, id) }
    }

    /** Custom models of [provider] shaped like manifest entries (`id`, `name`, `isDefault`, `kind`). */
    fun customEntriesFor(provider: String): List<JsonObject> =
        custom.filter { modelRuleAsciiEquals(it.provider, provider) }.map { model ->
            buildJsonObject {
                put("id", model.id)
                put("name", model.id)
                put("isDefault", false)
                put("kind", "chat")
            }
        }
}

/** Immutable snapshot of the `modelRules` config field. */
data class ModelRules(
    override val disabled: List<ModelRuleEntry> = emptyList(),
    override val mappings: List<ModelRuleMapping> = emptyList(),
    override val custom: List<ModelRuleCustomModel> = emptyList(),
    override val capabilities: List<ModelRuleCapabilityOverride> = emptyList(),
    override val seeded: List<String> = emptyList(),
    override val autoEnableNewModels: Boolean = false,
) : ModelRulesState {
    companion object {
        val DEFAULT: ModelRules = ModelRules()
    }
}

/** Mutable working copy used by pure mutations (see `ModelRulesMutations` / `ModelRulesStore`). */
class MutableModelRules(initial: ModelRules = ModelRules.DEFAULT) : ModelRulesState {
    override val disabled: MutableList<ModelRuleEntry> = initial.disabled.toMutableList()
    override val mappings: MutableList<ModelRuleMapping> = initial.mappings.toMutableList()
    override val custom: MutableList<ModelRuleCustomModel> = initial.custom.toMutableList()
    override val capabilities: MutableList<ModelRuleCapabilityOverride> = initial.capabilities.toMutableList()
    override val seeded: MutableList<String> = initial.seeded.toMutableList()
    override var autoEnableNewModels: Boolean = initial.autoEnableNewModels

    fun toModelRules(): ModelRules = ModelRules(
        disabled = disabled.toList(),
        mappings = mappings.toList(),
        custom = custom.toList(),
        capabilities = capabilities.toList(),
        seeded = seeded.toList(),
        autoEnableNewModels = autoEnableNewModels,
    )

    /** Replaces this working copy's contents with [other] (used by the store after persisting). */
    fun replaceWith(other: ModelRulesState) {
        disabled.clear()
        disabled.addAll(other.disabled)
        mappings.clear()
        mappings.addAll(other.mappings)
        custom.clear()
        custom.addAll(other.custom)
        capabilities.clear()
        capabilities.addAll(other.capabilities)
        seeded.clear()
        seeded.addAll(other.seeded)
        autoEnableNewModels = other.autoEnableNewModels
    }
}

fun ModelRules.toMutable(): MutableModelRules = MutableModelRules(this)

// ---------------------------------------------------------------------------
// Text normalization (mod.rs alias_valid / alias_name_valid, models::normalize_owned_by)
// ---------------------------------------------------------------------------

object ModelRuleText {
    const val ALIAS_MAX_BYTES: Int = 128
    const val ALIAS_NAME_MAX_CODE_POINTS: Int = 128
    const val OWNED_BY_MAX_CODE_POINTS: Int = 64

    /** Reasoning level normalization: owned by [ReasoningRules.normalize] (reasoning.rs not ported). */
    fun normalizeReasoning(value: String): String? = ReasoningRules.normalize(value)

    /** `models::normalize_owned_by`: trim; empty, over 64 chars or containing a control char -> null. */
    fun normalizeOwnedBy(raw: String): String? {
        val trimmed = modelRuleRustTrim(raw)
        if (trimmed.isEmpty()) return null
        if (trimmed.codePointCount(0, trimmed.length) > OWNED_BY_MAX_CODE_POINTS) return null
        if (trimmed.any { it.isISOControl() }) return null
        return trimmed
    }

    fun normalizeOwnedBy(raw: JsonElement?): String? = modelRuleTextOf(raw)?.let { normalizeOwnedBy(it) }

    /** `mod.rs alias_valid`: non-empty, <= 128 UTF-8 bytes, ASCII `[A-Za-z0-9-_./:]` only. */
    fun aliasValid(alias: String): Boolean {
        if (alias.isEmpty()) return false
        if (alias.toByteArray(Charsets.UTF_8).size > ALIAS_MAX_BYTES) return false
        return alias.all { c ->
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' ||
                c == '-' || c == '_' || c == '.' || c == '/' || c == ':'
        }
    }

    /** `mod.rs alias_name_valid`: non-empty, <= 128 code points, no whitespace or control chars. */
    fun aliasNameValid(alias: String): Boolean {
        if (alias.isEmpty()) return false
        if (alias.codePointCount(0, alias.length) > ALIAS_NAME_MAX_CODE_POINTS) return false
        return alias.none { modelRuleIsRustWhitespace(it) || it.isISOControl() }
    }
}

// ---------------------------------------------------------------------------
// Capability override normalization (core/capability.rs)
// ---------------------------------------------------------------------------

object ModelRuleCapabilities {
    /** Keys accepted inside a `capabilities[].values` map (canonical form). */
    val KEYS: List<String> = listOf(
        "maxInputTokens",
        "maxOutputTokens",
        "supportsToolCall",
        "supportsImages",
        "supportsVideo",
        "supportsReasoning",
    )

    val OVERRIDE_KEYS: List<String> = KEYS + listOf(
        "supportsImageGeneration",
        "supportsImageEditing",
        "reasoningLevels",
    )

    const val MAX_TOKEN_VALUE: Double = 100_000_000.0
    const val MAX_REASONING_LEVELS: Int = 16
    const val MAX_REASONING_LEVEL_CHARS: Int = 32

    private val BOOL_KEYS: Set<String> = setOf(
        "supportsToolCall",
        "supportsImages",
        "supportsVideo",
        "supportsReasoning",
        "supportsImageGeneration",
        "supportsImageEditing",
    )

    private val TOKEN_KEYS: Set<String> = setOf("maxInputTokens", "maxOutputTokens")

    /** Maps snake_case aliases to the canonical camelCase key; null for unknown keys. */
    fun canonicalKey(key: String): String? = when (key) {
        "supports_image_generation" -> "supportsImageGeneration"
        "supports_image_editing" -> "supportsImageEditing"
        in OVERRIDE_KEYS -> key
        else -> null
    }

    fun isTokenKey(key: String): Boolean = key in TOKEN_KEYS

    fun isBoolKey(key: String): Boolean = key in BOOL_KEYS

    fun isReasoningLevelsKey(key: String): Boolean = key == "reasoningLevels"

    /** `capability::normalize_value`: returns the normalized JSON value, or null to ignore. */
    fun normalizeValue(key: String, value: JsonElement): JsonElement? {
        val canonical = canonicalKey(key) ?: return null
        return when {
            isTokenKey(canonical) -> normalizeTokenValue(value)
            isBoolKey(canonical) -> modelRuleBoolOf(value)?.let { JsonPrimitive(it) }
            isReasoningLevelsKey(canonical) -> normalizeReasoningLevels(value)
            else -> null
        }
    }

    /**
     * Token limits: JSON numbers only, finite, within `[1, 1e8]`; truncated toward zero to an
     * integer (so `3.9` -> `3`, `1e2` -> `100`). Strings and booleans are rejected.
     */
    private fun normalizeTokenValue(value: JsonElement): JsonElement? {
        val primitive = value as? JsonPrimitive ?: return null
        if (primitive.isString || primitive is JsonNull) return null
        val number = primitive.content.toDoubleOrNull() ?: return null
        if (!number.isFinite()) return null
        if (number < 1.0 || number > MAX_TOKEN_VALUE) return null
        return JsonPrimitive(number.toLong())
    }

    /**
     * Reasoning levels: JSON array of <= 16 trimmed non-empty strings of <= 32 chars, no
     * whitespace or control chars, deduped ASCII-case-insensitively (first casing wins).
     */
    fun normalizeReasoningLevels(value: JsonElement?): JsonElement? {
        val array = value as? JsonArray ?: return null
        if (array.size > MAX_REASONING_LEVELS) return null
        val levels = ArrayList<String>()
        for (item in array) {
            val raw = modelRuleTextOf(item) ?: return null
            val trimmed = modelRuleRustTrim(raw)
            if (trimmed.isEmpty()) return null
            if (trimmed.codePointCount(0, trimmed.length) > MAX_REASONING_LEVEL_CHARS) return null
            if (trimmed.any { modelRuleIsRustWhitespace(it) || it.isISOControl() }) return null
            if (levels.none { modelRuleAsciiEquals(it, trimmed) }) levels.add(trimmed)
        }
        return buildJsonArray { levels.forEach { add(JsonPrimitive(it)) } }
    }

    /** `capability::normalize_object`: keeps canonical keys with normalized values, insertion order. */
    fun normalizeObject(value: JsonObject?): LinkedHashMap<String, JsonElement> {
        val out = LinkedHashMap<String, JsonElement>()
        if (value == null) return out
        for ((key, raw) in value) {
            val canonical = canonicalKey(key) ?: continue
            val normalized = normalizeValue(canonical, raw) ?: continue
            out[canonical] = normalized
        }
        return out
    }
}

// ---------------------------------------------------------------------------
// JSON codec (mod.rs from_raw / to_value)
// ---------------------------------------------------------------------------

object ModelRulesCodec {
    const val KEY: String = "modelRules"

    /** Parses the value of the `modelRules` field. Anything other than a JSON object yields defaults. */
    fun fromRulesValue(value: JsonElement?): ModelRules {
        val root = value as? JsonObject ?: return ModelRules.DEFAULT

        val disabled = ArrayList<ModelRuleEntry>()
        val disabledRaw = root["disabled"] as? JsonArray
        if (disabledRaw != null) {
            for (item in disabledRaw) {
                when (item) {
                    is JsonPrimitive -> {
                        val id = modelRuleTextOf(item)?.let { modelRuleRustTrim(it) } ?: continue
                        if (id.isNotEmpty()) disabled.add(ModelRuleEntry(null, id))
                    }
                    is JsonObject -> {
                        val id = modelRuleTrimmedText(item["id"]) ?: continue
                        disabled.add(ModelRuleEntry(modelRuleTrimmedText(item["provider"]), id))
                    }
                    else -> {}
                }
            }
        }

        val mappings = ArrayList<ModelRuleMapping>()
        val mappingsRaw = root["mappings"] as? JsonArray
        if (mappingsRaw != null) {
            for (item in mappingsRaw) {
                val obj = item as? JsonObject ?: continue
                val alias = modelRuleTrimmedText(obj["alias"]) ?: continue
                val target = modelRuleTrimmedText(obj["target"]) ?: continue
                mappings.add(
                    ModelRuleMapping(
                        alias = alias,
                        target = target,
                        provider = modelRuleTrimmedText(obj["provider"]),
                        reasoning = modelRuleTextOf(obj["reasoning"])?.let { ModelRuleText.normalizeReasoning(it) },
                        ownedBy = ModelRuleText.normalizeOwnedBy(obj["ownedBy"]),
                        enabled = modelRuleBoolOf(obj["enabled"]) ?: true,
                    ),
                )
            }
        }

        val custom = ArrayList<ModelRuleCustomModel>()
        val customRaw = root["custom"] as? JsonArray
        if (customRaw != null) {
            for (item in customRaw) {
                val obj = item as? JsonObject ?: continue
                val id = modelRuleTrimmedText(obj["id"]) ?: continue
                val provider = modelRuleTrimmedText(obj["provider"]) ?: continue
                custom.add(ModelRuleCustomModel(provider, id))
            }
        }

        val capabilities = ArrayList<ModelRuleCapabilityOverride>()
        val capabilitiesRaw = root["capabilities"] as? JsonArray
        if (capabilitiesRaw != null) {
            for (item in capabilitiesRaw) {
                val obj = item as? JsonObject ?: continue
                val id = modelRuleTrimmedText(obj["id"]) ?: continue
                val provider = modelRuleTrimmedText(obj["provider"]) ?: continue
                val values = ModelRuleCapabilities.normalizeObject(obj)
                if (values.isNotEmpty()) capabilities.add(ModelRuleCapabilityOverride(provider, id, values))
            }
        }

        val seeded = ArrayList<String>()
        val seededRaw = root["seeded"] as? JsonArray
        if (seededRaw != null) {
            for (item in seededRaw) {
                val text = modelRuleTextOf(item)?.let { modelRuleRustTrim(it) } ?: continue
                if (text.isNotEmpty()) seeded.add(text)
            }
        }

        return ModelRules(
            disabled = disabled,
            mappings = mappings,
            custom = custom,
            capabilities = capabilities,
            seeded = seeded,
            autoEnableNewModels = modelRuleBoolOf(root["autoEnableNewModels"]) ?: false,
        )
    }

    /** Parses a whole config object and reads its `modelRules` field (`ModelRules::from_raw`). */
    fun fromRaw(raw: JsonObject): ModelRules = fromRulesValue(raw[KEY])

    /** Reads the `modelRules` field from config JSON text. */
    fun fromRawJsonText(rawText: String): ModelRules {
        val root = Json.parseToJsonElement(rawText) as? JsonObject ?: return ModelRules.DEFAULT
        return fromRaw(root)
    }

    /** Parses the `modelRules` field value from JSON text. */
    fun fromRulesJsonText(text: String): ModelRules = fromRulesValue(Json.parseToJsonElement(text))

    /** `ModelRules::to_value`: the `modelRules` field value. Null-able keys are always present. */
    fun toRulesValue(rules: ModelRulesState): JsonObject = buildJsonObject {
        put("disabled", buildJsonArray {
            for (entry in rules.disabled) {
                if (entry.provider != null) {
                    add(buildJsonObject {
                        put("provider", entry.provider)
                        put("id", entry.id)
                    })
                } else {
                    add(JsonPrimitive(entry.id))
                }
            }
        })
        put("mappings", buildJsonArray {
            for (mapping in rules.mappings) {
                add(buildJsonObject {
                    put("alias", mapping.alias)
                    put("target", mapping.target)
                    put("provider", mapping.provider?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("reasoning", mapping.reasoning?.let { JsonPrimitive(it) } ?: JsonNull)
                    if (mapping.ownedBy != null) put("ownedBy", mapping.ownedBy)
                    if (!mapping.enabled) put("enabled", false)
                })
            }
        })
        put("custom", buildJsonArray {
            for (model in rules.custom) {
                add(buildJsonObject {
                    put("provider", model.provider)
                    put("id", model.id)
                })
            }
        })
        put("capabilities", buildJsonArray {
            for (entry in rules.capabilities) {
                add(buildJsonObject {
                    put("provider", entry.provider)
                    put("id", entry.id)
                    for ((key, value) in entry.values) put(key, value)
                })
            }
        })
        put("seeded", buildJsonArray { rules.seeded.forEach { add(JsonPrimitive(it)) } })
        put("autoEnableNewModels", rules.autoEnableNewModels)
    }

    /** Whole config object `{ "modelRules": ... }`. */
    fun toRaw(rules: ModelRulesState): JsonObject = buildJsonObject { put(KEY, toRulesValue(rules)) }

    fun toRulesJsonText(rules: ModelRulesState): String = toRulesValue(rules).toString()
}

// ---------------------------------------------------------------------------
// Manifest / shape helpers (models::shape_value_text, catalog::entry_id_in_manifest)
// ---------------------------------------------------------------------------

object ModelRuleShape {
    /** `models::shape_value_text`: strings as-is, null -> "", scalars via to_string, else JSON text. */
    fun valueText(value: JsonElement?): String = when (value) {
        null, is JsonNull -> ""
        is JsonPrimitive -> value.content
        else -> value.toString()
    }

    /** `models::model_id`: the manifest entry's `id` rendered via [valueText]. */
    fun modelId(entry: JsonObject): String? = entry["id"]?.let { valueText(it) }

    /**
     * `catalog::entry_id_in_manifest`: trimmed non-empty request; match `id` case-insensitively,
     * else match a string `name` case-insensitively. Returns the entry's `id`.
     */
    fun entryIdInManifest(manifest: List<JsonObject>, requested: String): String? {
        val wanted = modelRuleRustTrim(requested)
        if (wanted.isEmpty()) return null
        for (entry in manifest) {
            val id = modelId(entry) ?: continue
            if (modelRuleAsciiEquals(id, wanted)) return id
        }
        for (entry in manifest) {
            val name = modelRuleTextOf(entry["name"]) ?: continue
            if (modelRuleAsciiEquals(name, wanted)) return modelId(entry) ?: continue
        }
        return null
    }
}