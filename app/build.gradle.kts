plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// 避开被预览面板占用的旧 app/build 输出目录
layout.buildDirectory.set(rootProject.layout.projectDirectory.dir("build-app"))

android {
    namespace = "com.appguard.app"
    // 固定 NDK 版本：r26 起 libc 的 CRT 默认开启 ARMv8.5 的 BTI（生成 bti 指令），
    // 会在 Cortex-A55 等低端 SoC 上触发 SIGILL。r25 是最后一个 libc 不含 BTI 的版本，
    // 且足够新、静态链接在 Android 14 上兼容。必须用 r25，不能升级到 r26+。
    ndkVersion = "25.1.8937393"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "com.appguard.app"
        minSdk = 26
        targetSdk = 37
        versionCode = 2
        versionName = "2.1.0"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildFeatures {
        compose = true
    }

    // 原生 shell 守护进程 appguardd（C + CMake）。
    // CMake 里用 add_executable 生成带 PT_INTERP 的动态 PIE 可执行文件，并将
    // RUNTIME_OUTPUT_NAME 设为 libappguardd.so，让 AGP 自动打进 APK 的 lib/<abi>/ 目录。
    // 运行时由 adb shell 复制到 /data/local/tmp/appguardd 并 chmod +x 执行。
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    // Compose
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    debugImplementation(libs.androidx.compose.ui.tooling)

    // Navigation 3
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)

    // Room
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.lifecycle.runtime.ktx)

    // Serialization（Navigation3 的 NavKey 需要 @Serializable）
    implementation(libs.kotlinx.serialization.json)

    // Core
    implementation(libs.androidx.core.ktx)
    // TLS 1.3 exporter（ADB 无线配对）
    implementation(libs.conscrypt.android)

    // Coil
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    // Unit Tests
    testImplementation(libs.junit)
}
