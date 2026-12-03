plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "io.github.ninbyo02.remotest"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.ninbyo02.remotest"
        minSdk = 26
        targetSdk = 36
        versionCode = 35
        versionName = "0.16.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

dependencies {
    implementation(project(":infrared"))
    testImplementation(libs.junit)
    // Android supplies org.json at runtime; use its JVM implementation in tests.
    testImplementation("org.json:json:20180813")
    androidTestImplementation(libs.androidx.test.runner)
    // This test APK also hosts a LAMI-targeted maintenance Instrumentation.
    // Its classpath precedes LAMI, so Lifecycle common must match the target app.
    androidTestImplementation(libs.androidx.lifecycle.common)
    androidTestImplementation(libs.androidx.junit)
}
