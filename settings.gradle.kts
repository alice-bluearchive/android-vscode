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
        // Mozilla GeckoView 官方仓库
        maven { url = uri("https://maven.mozilla.org/maven2/") }
    }
}
rootProject.name = "TermuxVSCode"
include(":app")
