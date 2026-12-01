plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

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
    }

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

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("junit:junit:4.13.2")
}