plugins { id("com.android.application") version "8.13.2" }

android {
    namespace = "io.github.ninbyo02.lami.voicelearningprobe"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.github.ninbyo02.lami.voicelearningprobe"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("org.pytorch:executorch-android:1.4.0")
    implementation("androidx.work:work-runtime:2.10.1")
}
