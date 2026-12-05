plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.personal.whitenoise"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.personal.whitenoise"
        minSdk = 31
        // Deliberately 32: apps targeting 33+ can no longer turn Bluetooth on/off.
        // Do NOT raise this or the Bluetooth-off feature stops working.
        targetSdk = 32
        versionCode = 1
        versionName = "0.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // Personal sideloaded app; old targetSdk is intentional.
        disable += "ExpiredTargetSdkVersion"
        disable += "OldTargetApi"
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
