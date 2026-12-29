plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.agent2api.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.agent2api.android"
        minSdk = 26
        targetSdk = 35
        // 3*10000 + 7*100 + 6 → 30706；高于已发布的 0.1.0(1)，可覆盖升级。
        versionCode = 30706
        // 与产品版本对齐（上游 package.json / desktop-tauri Cargo.toml = 3.7.6）。
        versionName = "3.7.6"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += setOf("META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties", "META-INF/*.kotlin_module")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":gateway-core"))
    implementation(project(":provider-api"))
    implementation(project(":provider-openai-compat"))
    implementation(project(":gateway-http"))
    implementation(project(":data"))
    implementation(project(":service"))
    implementation(project(":work"))
    implementation(project(":ui"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.slf4j.nop)
}
