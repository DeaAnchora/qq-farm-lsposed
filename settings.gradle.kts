pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        maven { url = uri("https://maven.aliyun.com/repository/public") }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        google()
        mavenCentral()
        // de.robv.android.xposed:api:82 只存在于 jcenter 及其镜像（aliyun 保留）
        maven { url = uri("https://maven.aliyun.com/repository/public") }
    }
}

rootProject.name = "qqfarm-autolsposed"
include(":app")
