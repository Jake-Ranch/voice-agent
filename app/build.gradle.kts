import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 本地密钥放在 local.properties（已 gitignore）：CI / 别人 clone 时不存在，取空串，照样能编译
val localSecrets = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

fun localSecret(name: String): String =
    localSecrets.getProperty(name, "").replace("\\", "\\\\").replace("\"", "\\\"")

android {
    namespace = "io.github.jakeranch.voiceagent"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.jakeranch.voiceagent"
        minSdk = 26
        targetSdk = 35
        versionCode = 40
        versionName = "1.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf((project.findProperty("abi") as String?) ?: "arm64-v8a") }
        manifestPlaceholders["agentServiceExported"] =
            (project.findProperty("exportService") as String?) ?: "false"
        // 测试期内置密钥：写在 local.properties 里，构建时注入 BuildConfig
        buildConfigField("String", "DEEPSEEK_KEY", "\"${localSecret("deepseek.key")}\"")
        buildConfigField("String", "ZHIPU_KEY", "\"${localSecret("zhipu.key")}\"")
    }

    buildFeatures { buildConfig = true }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging {
        jniLibs { pickFirsts += listOf("**/libc++_shared.so") }
    }
}

dependencies {
    // 本地唤醒词 + 识别 + 端点检测（CI 下载到 libs/）
    implementation(files("libs/sherpa-onnx.aar"))

    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // 后台静默拍照
    implementation("androidx.camera:camera-core:1.3.4")
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.lifecycle:lifecycle-runtime:2.8.4")

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("junit:junit:4.13.2")
}