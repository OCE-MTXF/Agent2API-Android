package com.agent2api.service

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * g8-backup-secret：备份版本门禁（对齐上游 restore 拒绝更高 schema）、体量上限，
 * 以及账号合并导入的优先级重排（`accounts.priority` 唯一索引 + ABORT 插入，冲突会留下半截导入）。
 */
class G8BackupSecretBackupServiceTest {

    private fun account(provider: String, name: String, priority: Int) = BackupService.BackupAccount(
        provider = provider,
        name = name,
        priority = priority,
        enabled = true,
        credentials = JsonObject(emptyMap()),
    )

    @Test
    fun `accepts current and missing version but rejects newer versions`() {
        val current = BackupService.parse("""{"format":"agent2api.backup","version":1}""")
        assertTrue(current.accounts.isEmpty())
        val missingVersion = BackupService.parse("""{"format":"agent2api.backup"}""")
        assertTrue(missingVersion.accounts.isEmpty())

        val newer = runCatching { BackupService.parse("""{"format":"agent2api.backup","version":2}""") }
        assertTrue(newer.exceptionOrNull() is IllegalArgumentException)
        assertEquals(
            "备份来自更新版本的 Agent2API（版本 2 > 当前 1），请先升级本应用",
            newer.exceptionOrNull()?.message,
        )
    }

    @Test
    fun `rejects non-numeric or non-positive versions`() {
        for (version in listOf("\"abc\"", "0", "-1", "1.5", "null", "{}")) {
            val result = runCatching { BackupService.parse("""{"format":"agent2api.backup","version":$version}""") }
            assertEquals("version=$version", "备份版本号不合法", result.exceptionOrNull()?.message)
        }
    }

    @Test
    fun `rejects oversized backup text before parsing`() {
        val huge = " ".repeat(BackupService.MAX_BACKUP_CHARS + 1)
        val result = runCatching { BackupService.parse(huge) }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertEquals("备份文件过大（超过 8 MiB 上限）", result.exceptionOrNull()?.message)
    }

    @Test
    fun `keeps free priorities and skips existing or duplicate accounts`() {
        val accounts = listOf(
            account("openai-compat", "主账号", 2),
            account("openai-compat", "主账号", 3),
            account("anthropic", "", 0),
        )
        val plan = planAccountImport(accounts, existing = listOf("openai-compat\u0000主账号" to 2))

        assertEquals(2, plan.skipped) // 命中已存在 + 同批重复，两条都计入 skipped
        assertEquals(1, plan.toAdd.size)
        assertEquals("anthropic", plan.toAdd[0].name)
        assertEquals(0, plan.toAdd[0].priority)
    }

    @Test
    fun `remaps colliding priorities instead of aborting midway`() {
        val existing = listOf("openai-compat\u0000旧" to 1, "anthropic\u0000旧" to 5)
        val accounts = listOf(
            account("openai-compat", "A", 1),
            account("anthropic", "B", 5),
            account("openai-compat", "C", 1),
            account("anthropic", "D", 3),
        )
        val plan = planAccountImport(accounts, existing)

        val assigned = plan.toAdd.map { it.name to it.priority }
        assertEquals(listOf("A" to 6, "B" to 7, "C" to 8, "D" to 3), assigned)
        assertEquals(0, plan.skipped)
        val allPriorities = plan.toAdd.map { it.priority } + existing.map { it.second }
        assertEquals(allPriorities.size, allPriorities.toSet().size)
    }

    @Test
    fun `blank backup names normalize to provider and dedupe against existing`() {
        val accounts = listOf(account("openai-compat", "", 9), account("openai-compat", "  ", 9))
        val plan = planAccountImport(accounts, existing = emptyList())
        assertEquals(1, plan.toAdd.size)
        assertEquals("openai-compat", plan.toAdd[0].name)
        assertEquals(1, plan.skipped)

        val againstExisting = planAccountImport(
            listOf(account("openai-compat", "", 0)),
            existing = listOf("openai-compat\u0000openai-compat" to 0),
        )
        assertTrue(againstExisting.toAdd.isEmpty())
        assertEquals(1, againstExisting.skipped)
    }

    @Test
    fun `remapping does not overflow at int max priority`() {
        val existing = listOf("p\u0000x" to Int.MAX_VALUE)
        val plan = planAccountImport(listOf(account("p", "y", Int.MAX_VALUE)), existing)
        assertEquals(1, plan.toAdd.size)
        assertEquals(Int.MIN_VALUE, plan.toAdd[0].priority)
    }
}