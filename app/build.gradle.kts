plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.termuxvscode"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.termuxvscode"
        minSdk = 26
        // 必须锁 28：Android 10+ 按 targetSdk 划分 SELinux 域，29+ 会禁止执行
        // files/ 下的 proot 二进制（untrusted_app_29 取消 app_data_file 的 execute）
        targetSdk = 28
        versionCode = 50
        versionName = "3.0.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        getByName("debug") {
            // 固定 debug 密钥，云端与本地构建才能互相覆盖安装
            val ks = rootProject.file("keystore/debug.jks")
            if (ks.isFile) {
                storeFile = ks
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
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
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf("META-INF/*.kotlin_module")
        }
    }

    androidResources {
        noCompress += listOf("xz")
    }

    lint {
        disable += "ExpiredTargetSdkVersion"
        abortOnError = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    // rootfs 是 tar.xz，Android 没有内置 xz 解码器
    implementation("org.tukaani:xz:1.9")

    // GeckoView 显示 noVNC（桌面画面）
    implementation("org.mozilla.geckoview:geckoview-arm64-v8a:153.0.20260810162159")
}
