package com.agent2api.service

/**
 * 报表 CSV 单元格转义（纯函数，供仪表盘导出与单测复用）。
 *
 * 含逗号、双引号、换行（LF）或回车（CR）的单元格整体用双引号包裹，内部双引号加倍。
 * 旧实现漏了 `\r`：带 CR 的错误信息会原样写入，破坏导出的行结构。
 */
object ReportCsv {
    fun cell(value: String): String {
        val needsQuote = value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (needsQuote) "\"" + value.replace("\"", "\"\"") + "\"" else value
    }
}
