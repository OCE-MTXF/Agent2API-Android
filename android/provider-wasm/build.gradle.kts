plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":gateway-core"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.chicory.runtime)
    implementation(libs.chicory.wasm)
    implementation(libs.slf4j.nop)

    testImplementation(libs.junit)
}

tasks.test {
    useJUnit()
    // 真实插件包的联调用例通过 -Pa2aPluginDir=<解包目录> 启用，二进制不进仓库。
    providers.gradleProperty("a2aPluginDir").orNull?.let { systemProperty("a2a.plugin.dir", it) }
}
