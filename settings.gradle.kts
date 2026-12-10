pluginManagement {
    // Domestic mirrors first — the official Gradle plugin portal / Maven
    // Central are frequently unreachable from mainland China. Upstream
    // repositories remain as fallbacks.
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "eye-care-themes"
