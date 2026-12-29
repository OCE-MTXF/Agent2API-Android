package com.agent2api.service.plugin

import dev.agent2api.provider.wasm.PluginCallException
import dev.agent2api.provider.wasm.WireError
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * `crypto.pow.solve` 的宿主分发桥：只负责把纯求解器的结构化错误翻译成插件 ABI 的
 * `PluginCallException`，能力校验与参数解析全部留在 [PowSolver]（与上游
 * `wasm/pow.rs::crypto_pow_solve` 一致）。
 */
internal object PowDispatch {
    fun solve(capabilities: Set<String>, params: JsonObject): JsonElement = try {
        PowSolver.solve(capabilities, params)
    } catch (error: PowSolver.PowException) {
        throw PluginCallException(WireError(error.message ?: "算力计算失败", code = error.code))
    }
}
