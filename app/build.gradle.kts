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
        /**
         * targetSdk 必须停留在 28，不能升到 29+。
         *
         * 原因：Android 10 起按 targetSdkVersion 把应用划入不同的 SELinux 域，
         * untrusted_app_29 及更高的域对 app_data_file（files/ cache/ code_cache/）
         * 取消了 execute 权限。于是 `files/langs/python/bin/python3` 这种落在私有目录的
         * ELF 一执行就是 EACCES（bash 报 "Permission denied"），即使 chmod 755 也没用。
         *
         * 本项目是一个 Termux 式的 Linux 用户态载体：语言包只能下载到私有目录，
         * 无法预置进 APK 的 nativeLibraryDir，因此只能沿用 Termux 自己的做法 —— 锁 28。
         * 代价是不能用 MANAGE_EXTERNAL_STORAGE，共享存储改走 legacy + WRITE_EXTERNAL_STORAGE。
         */
        targetSdk = 28
        versionCode = 32
        versionName = "2.5.2"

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
        // CS.pkg 是压缩包、vsix 本身也是 zip，再压缩一次毫无意义且极慢，直接 store
        noCompress += listOf("pkg", "vsix", "xz")
    }

    lint {
        // targetSdk 28 是刻意选择（见 defaultConfig 里的说明），不要让 lint 当成错误
        disable += "ExpiredTargetSdkVersion"
        abortOnError = false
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

    // 内核包 CS.pkg 用 xz 压缩（约 200 MB -> 100 MB），Android 没有内置 xz 解码器，
    // 这个库只有 ~300 KB，纯 Java，用来喂给系统 tar
    implementation("org.tukaani:xz:1.9")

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
