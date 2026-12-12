plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.matthew.pctc"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.matthew.pctc"
        minSdk = 24
        targetSdk = 35
        versionCode = 4
        versionName = "1.3.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with the debug key so "Build APK" gives you something installable right away.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        jniLibs {
            // The built-in emulator's cores (app/src/main/jniLibs) are unpacked on install so they can be loaded
            // by file path, and must not be stripped (PPSSPP breaks when it is).
            useLegacyPackaging = true
            keepDebugSymbols += setOf("*/*/*_libretro_android.so")
        }
    }
}

dependencies {
    // Built-in emulator: LibretroDroid runs the bundled libretro cores (GPL-3.0, github.com/Swordfish90/LibretroDroid)
    implementation("com.github.Swordfish90:LibretroDroid:0.14.0")
    implementation("androidx.activity:activity-ktx:1.7.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
