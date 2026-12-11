import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "vn.servio.customer"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "vn.servio.customer"
        minSdk = 26
        targetSdk = 36
        // Minutes since 2026-01-01 UTC of the last git commit: every merged change is newer than the one before, which
        // the in-app update check compares (core AppUpdater, publish-update.ps1). Read with providers.exec so the
        // configuration cache sees a new commit (System.currentTimeMillis() stayed frozen in the cache). Without git:
        // the build time. ponytail: uncommitted changes keep the version of the last commit.
        val buildMinute = runCatching {
            providers.exec { commandLine("git", "log", "-1", "--format=%ct") }.standardOutput.asText.get().trim().toLong() / 60L
        }.getOrElse { System.currentTimeMillis() / 60_000L }.minus(29_453_760L).toInt()
        versionCode = buildMinute
        versionName = "1.0." + buildMinute
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Demo only: release APK is signed with the debug key so it can be installed directly.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    buildFeatures {
        buildConfig = true
        viewBinding = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.osmdroid.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}
