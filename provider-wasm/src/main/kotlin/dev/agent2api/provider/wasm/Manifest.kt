package dev.agent2api.provider.wasm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** `pack.json` 里的一个提供商条目：一个插件包可能声明多个提供商 id。 */
data class PackProvider(
    val id: String,
    val label: String,
    val order: Int,
    val defaultEnabled: Boolean,
)

/** 插件包清单（`pack.json`），字段与上游 `PackManifest` 保持一致的最小子集。 */
data class PackManifest(
    val id: String,
    val name: String,
    val description: String,
    val version: String,
    val protocol: Int,
    val providers: List<PackProvider>,
    val wasmFile: String,
    val icons: Map<String, List<String>>,
    /** 图标目录（上游 `pack.json` 里的 `icons: "assets"` 形态），目录下的图片由 UI 自行挑选。 */
    val iconDir: String? = null,
) {
    val primaryProvider: PackProvider? get() = providers.firstOrNull()

    companion object {
        /** 从 `pack.json` 解析清单；缺省字段按上游约定补默认值。 */
        fun parse(json: JsonObject, fallbackId: String = "pack"): PackManifest {
            val id = (json["id"] as? JsonPrimitive)?.content ?: fallbackId
            val providers = (json["providers"] as? JsonArray).orEmpty().mapNotNull { element ->
                (element as? JsonObject)?.let { entry ->
                    val providerId = (entry["id"] as? JsonPrimitive)?.content ?: return@let null
                    PackProvider(
                        id = providerId,
                        label = (entry["label"] as? JsonPrimitive)?.content ?: providerId,
                        order = (entry["order"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0,
                        defaultEnabled = (entry["default_enabled"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: true,
                    )
                }
            }
            val entry = json["entry"] as? JsonObject
            val wasmFile = entry?.values?.firstNotNullOfOrNull { (it as? JsonPrimitive)?.content }
            val iconValue = json["icons"]
            val iconDir = (iconValue as? JsonPrimitive)?.content
            val icons = (iconValue as? JsonObject)?.mapValues { (_, value) ->
                when (value) {
                    is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.content }
                    is JsonPrimitive -> listOfNotNull(value.content)
                    else -> emptyList()
                }
            }.orEmpty()
            return PackManifest(
                id = id,
                name = (json["name"] as? JsonPrimitive)?.content ?: id,
                description = (json["description"] as? JsonPrimitive)?.content ?: "",
                version = (json["version"] as? JsonPrimitive)?.content ?: "0.0.0",
                protocol = (json["protocol"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 1,
                providers = providers,
                wasmFile = wasmFile ?: "${id.removePrefix("agent2api-wasm-")}.wasm",
                icons = icons,
                iconDir = iconDir,
            )
        }
    }
}
