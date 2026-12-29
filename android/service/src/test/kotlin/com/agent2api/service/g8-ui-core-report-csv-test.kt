package com.agent2api.service

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * g8-ui-core: 报表 CSV 单元格转义。
 *
 * 转义逻辑原先私有在 ui 模块的 DashboardScreen.kt（csvCell），迁移到 :service 的 [ReportCsv]
 * 后可在纯 JVM 单测里覆盖；旧实现只判断 ',' '"' '\n'，漏了单独的 '\r'。
 */
class G8UiCoreReportCsvTest {

    @Test
    fun `普通单元格原样返回`() {
        assertEquals("gpt-4o", ReportCsv.cell("gpt-4o"))
        assertEquals("", ReportCsv.cell(""))
        assertEquals("prefix suffix", ReportCsv.cell("prefix suffix"))
    }

    @Test
    fun `含逗号的单元格整体加引号`() {
        assertEquals("\"a,b\"", ReportCsv.cell("a,b"))
        assertEquals("1,2,3", listOf("1", "2", "3").joinToString(",") { ReportCsv.cell(it) })
    }

    @Test
    fun `含换行的单元格整体加引号`() {
        assertEquals("\"line1\nline2\"", ReportCsv.cell("line1\nline2"))
    }

    @Test
    fun `双引号按 CSV 规则加倍`() {
        assertEquals("\"say \"\"hi\"\"\"", ReportCsv.cell("say \"hi\""))
        assertEquals("\"a\"\"b,c\"", ReportCsv.cell("a\"b,c"))
    }

    @Test
    fun `单独回车也必须加引号`() {
        // 旧实现漏掉 '\r'：含单独 CR 的错误信息会原样写入，破坏导出的行结构。
        assertEquals("\"line1\rline2\"", ReportCsv.cell("line1\rline2"))
        assertEquals("\"line1\r\nline2\"", ReportCsv.cell("line1\r\nline2"))
    }

    @Test
    fun `多列拼接后含特殊字符的单元格仍保持列数`() {
        val line = listOf("2026-12-27 10:00:00", "a,b", "x\r\ny", "")
            .joinToString(",") { ReportCsv.cell(it) }
        assertEquals("2026-12-27 10:00:00,\"a,b\",\"x\r\ny\",", line)
    }
}