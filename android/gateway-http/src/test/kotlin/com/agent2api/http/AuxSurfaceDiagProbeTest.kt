package com.agent2api.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import org.junit.Test

/** 临时诊断探针（triage 结束后删除）：打印实际响应状态与响应体。 */
class AuxSurfaceDiagProbeTest {

    @Test
    fun probe() = testApplication {
        val keys = listOf(
            ApiKeyRecord(id = 1, name = "测试 Key", key = "sk-test"),
            ApiKeyRecord(id = 6, name = "限定 Key", key = "sk-scoped", scopeModels = listOf("another-model")),
        )
        application { gatewayModule(testDeps(keys = keys), ServerConfig()) }

        val a = client.get("/v1beta/models/models/gpt-test") { header("x-goog-api-key", "sk-test") }
        println("PROBE1 status=${a.status} body=${a.bodyAsText()}")
        val b = client.get("/v1beta/models/gpt-test") { header("x-goog-api-key", "sk-test") }
        println("PROBE2 status=${b.status} body=${b.bodyAsText()}")
        val c = client.get("/v1beta/models") { header("x-goog-api-key", "sk-test") }
        println("PROBE3 status=${c.status} body=${c.bodyAsText()}")
        val d = client.get("/v1/models/gpt-test") { header("Authorization", "Bearer sk-scoped") }
        println("PROBE4 status=${d.status} body=${d.bodyAsText()}")
        val e = client.get("/v1/models/gpt-test") { header("Authorization", "Bearer sk-test") }
        println("PROBE5 status=${e.status} body=${e.bodyAsText()}")
    }
}
