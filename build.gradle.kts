plugins {
    // GeckoView 153 传递依赖 media3 1.10.1 / core 1.18.0，要求 AGP >= 8.9.1 + compileSdk 36
    id("com.android.application") version "8.13.2" apply false
    // 传递依赖把 kotlin-stdlib 提升到 2.3.x，必须用 2.2.10（可读 2.3 元数据）
    id("org.jetbrains.kotlin.android") version "2.2.10" apply false
}
