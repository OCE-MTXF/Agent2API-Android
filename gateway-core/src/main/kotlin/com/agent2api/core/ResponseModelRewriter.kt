package com.agent2api.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Wire protocol of a native upstream response body.
 *
 * Mirrors upstream v3.7.6 `protocol::WireProtocol` for the purposes of
 * response model rewriting. This is intentionally separate from
 * [ClientProtocol], which has no Gemini member in the Android runtime.
 */
enum class NativeResponseProtocol {
    CHAT,
    ANTHROPIC,
    RESPONSES,
    GEMINI,
}

/** Result of [ResponseModelRewriter.rewrite]; [body] is the original value when [changed] is false. */
data class ResponseModelRewrite(
    val body: JsonObject,
    val changed: Boolean,
)

/**
 * Pure port of upstream v3.7.6 `core/protocol/native.rs::rewrite_response_model`
 * (and its `replace_model` helper), reachable upstream through #997
 * "rewrite response model to requested model when mapped".
 *
 * Rules, in upstream order:
 * - An empty requested model never changes anything.
 * - `model` at the top level is replaced when present, unless it is already
 *   the exact requested JSON string. A non-string existing value is replaced too.
 * - Anthropic also rewrites `message.model`; Responses also rewrites
 *   `response.model`; Gemini rewrites `modelVersion` (also creating it only when
 *   that key already exists); Chat ignores nested/misc fields.
 * - Missing containers/keys and non-object nested values are left untouched;
 *   all other fields (including signed/encrypted content) are preserved.
 */
object ResponseModelRewriter {

    fun rewrite(
        protocol: NativeResponseProtocol,
        body: JsonObject,
        requestedModel: String,
    ): ResponseModelRewrite {
        if (requestedModel.isEmpty()) return ResponseModelRewrite(body, changed = false)

        val top = replaceModel(body, requestedModel)
        var out = top.first
        var changed = top.second

        when (protocol) {
            NativeResponseProtocol.ANTHROPIC -> {
                val message = out["message"] as? JsonObject ?: return ResponseModelRewrite(out, changed)
                val nested = replaceModel(message, requestedModel)
                if (nested.second) {
                    out = out.withField("message", nested.first)
                    changed = true
                }
            }
            NativeResponseProtocol.RESPONSES -> {
                val response = out["response"] as? JsonObject ?: return ResponseModelRewrite(out, changed)
                val nested = replaceModel(response, requestedModel)
                if (nested.second) {
                    out = out.withField("response", nested.first)
                    changed = true
                }
            }
            NativeResponseProtocol.GEMINI -> {
                if (out.containsKey("modelVersion")) {
                    val current = out["modelVersion"]
                    if (!current.isJsonString(requestedModel)) {
                        out = out.withField("modelVersion", JsonPrimitive(requestedModel))
                        changed = true
                    }
                }
            }
            NativeResponseProtocol.CHAT -> Unit
        }
        return ResponseModelRewrite(out, changed)
    }

    private fun replaceModel(body: JsonObject, requestedModel: String): Pair<JsonObject, Boolean> {
        if (!body.containsKey("model")) return body to false
        if (body["model"].isJsonString(requestedModel)) return body to false
        return body.withField("model", JsonPrimitive(requestedModel)) to true
    }

    private fun JsonElement?.isJsonString(expected: String): Boolean =
        this is JsonPrimitive && isString && content == expected

    private fun JsonObject.withField(key: String, value: JsonElement): JsonObject {
        val copy = LinkedHashMap<String, JsonElement>(size + 1)
        copy.putAll(this)
        copy[key] = value
        return JsonObject(copy)
    }
}
