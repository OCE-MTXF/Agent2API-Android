pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "Agent2API-Android"

include(
    ":provider-api",
    ":gateway-core",
    ":provider-openai-compat",
    ":provider-wasm",
    ":gateway-http",
    ":data",
    ":service",
    ":work",
    ":ui",
    ":app",
)
