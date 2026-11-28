plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.termuxvscode"
    // GeckoView 153 传递依赖 media3 1.10.1 / core 1.18.0 强制要求 compileSdk 36
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.termuxvscode"
        minSdk = 26
        targetSdk = 36
        versionCode = 6
        versionName = "2.2-language-store"

        // 只保留 arm64-v8a：GeckoView 是体积大户，单架构可省下约 3/4 的 .so 体积
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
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

    packaging {
        jniLibs {
            // GeckoView 需要 .so 被解压到 nativeLibraryDir 后由 System.loadLibrary 加载
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf("META-INF/*.kotlin_module")
        }
    }

    androidResources {
        // CS.pkg 是压缩包，再压缩一次毫无意义且极慢，直接 store
        noCompress += listOf("pkg")
    }
}

// Kotlin 2.x 推荐写法（替代已废弃的 android.kotlinOptions）
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    // 语言包市场列表
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    // ── Mozilla GeckoView（Firefox 内核）────────────────────────────────────
    // 采用 arm64-v8a 架构专属产物，APK 只含 arm64 的 libxul.so 等，
    // 相比通用 geckoview 产物可显著减小体积。
    //
    // 版本说明：153.0.20260810162159 是「最新且不强制 compileSdk 37」的稳定版。
    // GeckoView 154+ 的 AAR 元数据要求 minCompileSdk=37（minor 2），
    // 会强制升级到 AGP 9.x + Gradle 9.x + compileSdk 37；为保证 CI 可稳定出包，
    // 这里锁定 153。待工具链升级后可平滑替换为 161.0.20261118180411 及以上。
    implementation("org.mozilla.geckoview:geckoview-arm64-v8a:153.0.20260810162159")
}
