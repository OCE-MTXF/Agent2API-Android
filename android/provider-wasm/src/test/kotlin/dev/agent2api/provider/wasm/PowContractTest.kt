package dev.agent2api.provider.wasm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 上游 `wasm/pow.rs::crypto.pow.solve` 的宿主契约测试：`crypto.pow.v1` 必须被诚实广告，
 * 且 `init` 回包携带与方法自描述一致的 `pow` 契约（数值与上游常量一一对应）。
 */
class PowContractTest {
    private fun JsonObject.int(name: String): Int = getValue(name).jsonPrimitive.int

    private fun JsonObject.long(name: String): Long = getValue(name).jsonPrimitive.long

    private fun JsonObject.string(name: String): String = getValue(name).jsonPrimitive.content

    @Test
    fun hostCapabilitiesAdvertiseGenericPowWithoutDependencyOrProviderRestriction() {
        assertTrue("crypto.pow.v1" in HOST_CAPABILITIES)
        assertEquals(48, HOST_CAPABILITIES.size)
        val powStatus = capabilityReport(listOf("crypto.pow.v1")).single()
        assertTrue(CapabilityState.Supported == powStatus.state)
        assertTrue(powStatus.note == null)
    }

    @Test
    fun powContractMatchesUpstreamMethodAndAlgorithms() {
        val pow = POW_CONTRACT
        assertEquals("crypto.pow.v1", pow.string("capability"))
        assertEquals("crypto.pow.solve", pow.string("method"))
        assertEquals(
            listOf("cap_sha256", "sha256_prefix", "keccak256_match", "deepseek_hash_v1"),
            (pow["algorithms"] as JsonArray).map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun powContractLimitsMatchUpstreamConstants() {
        val limits = POW_CONTRACT["limits"] as JsonObject
        assertEquals(4, limits.int("maxConcurrent"))
        assertEquals(60L, limits.long("maxSeconds"))
        assertEquals(8_000_000L, limits.long("maxHashes"))
        assertEquals(2_000_000L, limits.long("maxDifficulty"))
        assertEquals(100, limits.int("maxItems"))
        assertEquals(512, limits.int("maxPrefixBytes"))
        assertEquals(8, limits.int("maxHexPrefixNibbles"))
        assertEquals(4_000_000L, limits.long("maxNoncePerItem"))
    }

    @Test
    fun hostContractExposesPowUnderDedicatedKeyAndKeepsOwnLimits() {
        val contract = hostContract()
        assertEquals(POW_CONTRACT, contract["pow"] as JsonObject)
        // pow 契约挂在独立 key 下，不并入通用 limits；通用 16 MiB 消息上限保持不变。
        assertTrue("maxHashes" !in (contract["limits"] as JsonObject))
        assertEquals(
            16 * 1024 * 1024,
            (contract["limits"] as JsonObject)["messageBytes"]?.jsonPrimitive?.content?.toInt(),
        )
    }
}
