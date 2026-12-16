plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "uk.bedroomcodestudios.narrate"
    compileSdk = 35

    defaultConfig {
        applicationId = "uk.bedroomcodestudios.narrate"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    // Same key every build, so new APKs install over the old one.
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("keystore/narrate-debug.jks")
            storePassword = "narrate"
            keyAlias = "narrate"
            keyPassword = "narrate"
        }
    }

    buildTypes {
        debug { signingConfig = signingConfigs.getByName("debug") }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
