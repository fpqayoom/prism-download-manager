plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.prism.engine"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.prism.engine"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.4.6"
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Test signing only, so the APK can be installed. CI makes a new debug key on every
            // run: uninstall the previous build first. Use a real keystore before distributing.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    // Must equal the version of `rustls-platform-verifier-android` in Cargo.lock.
    implementation("org.rustls:rustls-platform-verifier:0.2.0")
}
