package com.agent2api.service.plugin

import dev.agent2api.provider.wasm.POW_CONTRACT
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 锁定两处 POW 契约的单一事实来源：provider-wasm 清单声明的 `POW_CONTRACT`
 * 必须与 service 纯求解器 `PowSolver.contract()` 完全一致，防止只改一边造成漂移。
 */
class PowContractDriftTest {
    @Test
    fun manifestContractEqualsSolverContract() {
        assertEquals(POW_CONTRACT, PowSolver.contract())
    }

    @Test
    fun contractCarriesEveryUpstreamAlgorithm() {
        val algorithms = PowSolver.contract()["algorithms"]!!.toString()
        listOf("cap_sha256", "sha256_prefix", "keccak256_match", "deepseek_hash_v1").forEach {
            assertEquals(true, algorithms.contains("\"$it\""))
        }
    }
}
