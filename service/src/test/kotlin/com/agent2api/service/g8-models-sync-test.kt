package com.agent2api.service

import com.agent2api.core.ModelBinding
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * g8-models：`ModelSync.merge` 合并策略的回归用例。
 *
 * 同步发现的模型只能补新条目或更新上游真名，不能覆盖用户在映射页设置的启用开关与优先级。
 */
class G8ModelsSyncTest {

    private fun binding(
        model: String,
        provider: String = "openai-compat",
        upstream: String = model,
        enabled: Boolean = true,
        priority: Int = 0,
    ) = ModelBinding(model = model, provider = provider, upstreamModel = upstream, enabled = enabled, priority = priority)

    @Test
    fun `merge keeps a disabled binding disabled when the upstream id changes`() {
        val existing = listOf(
            binding("claude-3", provider = "anthropic", upstream = "claude-3-old", enabled = false, priority = 2),
        )
        val discovered = listOf(binding("claude-3", provider = "anthropic", upstream = "claude-3-5-sonnet"))

        val merged = ModelSync.merge(existing, discovered)

        assertEquals(1, merged.size)
        val only = merged.single()
        assertEquals("claude-3-5-sonnet", only.upstreamModel)
        assertEquals(false, only.enabled)
        assertEquals(2, only.priority)
    }

    @Test
    fun `merge applies the later upstream id when one batch repeats the same mapping`() {
        val discovered = listOf(
            binding("gpt-4o", upstream = "first"),
            binding("gpt-4o", upstream = "second"),
        )

        val merged = ModelSync.merge(emptyList(), discovered)

        assertEquals(1, merged.size)
        assertEquals("second", merged.single().upstreamModel)
    }

    @Test
    fun `merge leaves existing bindings absent from discovery untouched`() {
        val existing = listOf(binding("manual-model", provider = "custom", upstream = "manual-model"))
        val discovered = listOf(binding("gpt-4o"))

        val merged = ModelSync.merge(existing, discovered)

        assertEquals(listOf("manual-model", "gpt-4o"), merged.map { it.model })
        assertEquals(binding("manual-model", provider = "custom", upstream = "manual-model"), merged.first())
    }
}