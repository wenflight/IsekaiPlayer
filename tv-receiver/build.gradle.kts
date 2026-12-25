import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.fiepi.media.tvreceiver"

    buildToolsVersion = config.versions.android.buildTools.get()
    ndkVersion = config.versions.android.ndk.get()

    compileSdk {
        val sdk = config.versions.android.compileSdk.get()
        version = release(sdk.substringBefore('.').toInt()) {
            sdk.substringAfter('.', "").toIntOrNull()?.let { minorApiLevel = it }
        }
    }

    defaultConfig {
        applicationId = "com.fiepi.media.tvreceiver"
        minSdk = 26
        targetSdk = config.versions.android.targetSdk.get().toInt()
        versionCode = config.versions.app.versionCode.get().toInt()
        versionName = config.versions.app.versionName.get()
    }

    splits {
        abi {
            isEnable = true
            isUniversalApk = false
            reset()
            listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64").forEach { abiName ->
                if (File(rootProject.projectDir, "external/prebuilt/$abiName").exists()) {
                    include(abiName)
                }
            }
        }
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("../keystore/debug/debug.jks")
            storePassword = "password"
            keyAlias = "debug"
            keyPassword = "password"
        }

        create("release") {
            loadTvReleaseSigningInfo(rootProject.file("keystore/release"))?.let { info ->
                storeFile = info.storeFile
                keyAlias = info.keyAlias
                storePassword = info.storePassword
                keyPassword = info.keyPassword
            }
        }
    }

    buildTypes {
        release {
            optimization {
                enable = true
            }
            val releaseSigning = signingConfigs.findByName("release")
            signingConfig =
                if (releaseSigning?.storeFile != null && releaseSigning.storeFile?.exists() == true) {
                    releaseSigning
                } else {
                    signingConfigs.getByName("debug")
                }
        }
        debug {
            applicationIdSuffix = ".debug"
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(config.versions.jdk.get())
        targetCompatibility = JavaVersion.toVersion(config.versions.jdk.get())
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

base {
    archivesName = "IsekaiCast-TV-v${android.defaultConfig.versionName}"
}

kotlin {
    jvmToolchain(config.versions.jdk.get().toInt())
    compilerOptions {
        jvmTarget = JvmTarget.fromTarget(config.versions.jdk.get())
    }
}

dependencies {
    implementation(project(":libmpv"))
    implementation(project(":libffmpeg"))
    implementation(project(":cast-protocol"))
    implementation(project(":cast-scrcpy"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.media.exoplayer)
    implementation(libs.androidx.media.exoplayer.hls)
    implementation(libs.androidx.media.ui)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)

    testImplementation(libs.test.junit)
}

private data class TvSigningInfo(
    val storeFile: File,
    val keyAlias: String,
    val storePassword: String,
    val keyPassword: String
)

private fun loadTvReleaseSigningInfo(releaseDir: File): TvSigningInfo? {
    if (!releaseDir.exists()) return null
    val pointerFile =
        releaseDir.listFiles()?.firstOrNull { it.isFile && it.extension == "txt" } ?: return null
    val externalPath =
        pointerFile.readLines().firstOrNull { it.trim().isNotEmpty() }?.trim() ?: return null
    val resolved = if (externalPath.startsWith("~")) {
        externalPath.replaceFirst("~", System.getProperty("user.home"))
    } else {
        externalPath
    }
    val externalFile = File(resolved)
    if (!externalFile.exists()) return null

    val props = Properties()
    externalFile.inputStream().use { props.load(it) }

    val storeFilePath = props.getProperty("storeFile")
        ?: props.getProperty("storeFilePath")
        ?: props.getProperty("path")
    val alias = props.getProperty("keyAlias") ?: props.getProperty("alias")
    val storePass = props.getProperty("storePassword")
        ?: props.getProperty("storePass")
        ?: props.getProperty("password")
    val keyPass = props.getProperty("keyPassword")
        ?: props.getProperty("keyPass")
        ?: storePass

    if (storeFilePath.isNullOrEmpty() || alias.isNullOrEmpty() || storePass.isNullOrEmpty()) return null
    val jksPath = if (storeFilePath.startsWith("~")) {
        storeFilePath.replaceFirst("~", System.getProperty("user.home"))
    } else {
        storeFilePath
    }
    val jksFile = File(jksPath)
    if (!jksFile.exists()) return null

    return TvSigningInfo(jksFile, alias, storePass, keyPass ?: storePass)
}
