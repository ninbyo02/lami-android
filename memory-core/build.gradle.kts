plugins { kotlin("multiplatform") version "2.3.20" }
kotlin {
    jvm()
    // Native Apple tooling is intentionally required only on macOS.
    if (System.getProperty("os.name").startsWith("Mac")) {
        iosArm64()
        iosSimulatorArm64()
    }
    sourceSets {
        commonTest.dependencies { implementation(kotlin("test")) }
    }
}
