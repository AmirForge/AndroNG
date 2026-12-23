plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val stageScannerCore = tasks.register<Sync>("stageScannerCore") {
    from(rootProject.file("app/libs/arm64-v8a/libaether.so"))
    into(layout.buildDirectory.dir("scanner-jni/arm64-v8a"))
}
val stageSocialProbe = tasks.register<Sync>("stageSocialProbe") {
    from(rootProject.file("app/src/main/java/com/v2ray/ang/core/AetherSocialProbe.kt"))
    into(layout.buildDirectory.dir("scanner-probe"))
}

android {
    namespace = "com.v2meda.scanner"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.v2meda.scanner"
        minSdk = 28
        targetSdk = 36
        versionCode = 3
        versionName = "0.1.2"
        ndk { abiFilters.add("arm64-v8a") }
    }
    buildFeatures { compose = true }
    sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.dir("scanner-jni").get().asFile)
    packaging { jniLibs.useLegacyPackaging = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        sourceSets.named("main") { kotlin.srcDir(stageSocialProbe) }
    }
}

tasks.named("preBuild").configure { dependsOn(stageScannerCore) }

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.lifecycle.viewmodel.ktx)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    constraints {
        implementation("androidx.savedstate:savedstate:1.3.3")
        implementation("androidx.savedstate:savedstate-ktx:1.3.3")
        implementation("androidx.savedstate:savedstate-compose:1.3.3")
        implementation("androidx.profileinstaller:profileinstaller:1.4.1")
        implementation("androidx.concurrent:concurrent-futures:1.2.0")
        implementation("com.squareup.okio:okio:3.10.2")
        implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk8:2.2.10")
        implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk7:2.2.10")
    }
}
