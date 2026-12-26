import java.io.IOException
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val signingPropertiesFile = System.getenv("QQFARM_SIGNING_PROPS")
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?: file("${System.getProperty("user.home")}/.qqfarm-release-signing/signing.properties")

val releaseSigningProperties = Properties().apply {
    if (signingPropertiesFile.isFile) {
        try {
            signingPropertiesFile.inputStream().use { load(it) }
        } catch (_: IOException) {
            clear()
        } catch (_: IllegalArgumentException) {
            clear()
        }
    }
}
val releaseStoreFile = releaseSigningProperties.getProperty("storeFile")
    ?.takeIf { it.isNotBlank() }
    ?.let { signingPropertiesFile.parentFile.resolve(it) }
val hasReleaseSigning = releaseStoreFile?.isFile == true &&
    listOf("storePassword", "keyAlias", "keyPassword").all {
        !releaseSigningProperties.getProperty(it).isNullOrBlank()
    }

android {
    namespace = "io.github.deaanchora.qqfarm"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.deaanchora.qqfarm"
        minSdk = 26
        targetSdk = 35
        versionCode = 12
        versionName = "1.1.1"
    }

    if (hasReleaseSigning) {
        signingConfigs.create("release") {
            storeFile = releaseStoreFile
            storePassword = releaseSigningProperties.getProperty("storePassword")
            keyAlias = releaseSigningProperties.getProperty("keyAlias")
            keyPassword = releaseSigningProperties.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        // Xposed API 只用于编译，绝不打包
        resources.excludes += setOf("META-INF/*.kotlin_module")
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    // Xposed API 82：仅编译期，compileOnly 保证不会进入 APK dex
    compileOnly("de.robv.android.xposed:api:82")
    // 仅使用 Android 原生控件（无 androidx 依赖），降低体积与运行时风险
}
