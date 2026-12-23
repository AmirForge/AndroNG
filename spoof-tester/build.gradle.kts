plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.v2meda.spooftester"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.v2meda.spooftester"
        minSdk = 29
        targetSdk = 34
        versionCode = 3
        versionName = "0.3"
        ndk { abiFilters.add("arm64-v8a") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

dependencies {
    implementation(files(rootProject.file("app/libs/libv2ray.aar")))
}
