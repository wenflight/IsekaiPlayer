@file:Suppress("UnstableApiUsage")

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.isekaicast.scrcpy"

    buildToolsVersion = config.versions.android.buildTools.get()

    compileSdk {
        val sdk = config.versions.android.compileSdk.get()
        version = release(sdk.substringBefore('.').toInt()) {
            sdk.substringAfter('.', "").toIntOrNull()?.let { minorApiLevel = it }
        }
    }

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "consumer-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(config.versions.jdk.get())
        targetCompatibility = JavaVersion.toVersion(config.versions.jdk.get())
    }
}

kotlin {
    jvmToolchain(config.versions.jdk.get().toInt())
    compilerOptions {
        jvmTarget = JvmTarget.fromTarget(config.versions.jdk.get())
    }
}

dependencies {
    // 轻量纯 Kotlin/Java ADB-over-TCP 客户端（约 101KB，无原生库，零 Media3/Compose 依赖）
    implementation("dev.mobile:dadb:1.2.10")
    implementation(libs.kotlinx.coroutines.android)
}
