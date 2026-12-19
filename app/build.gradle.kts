plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.lilithivey.ember"
    compileSdk { version = release(36) { minorApiLevel = 1 } }

    defaultConfig {
        applicationId = "com.lilithivey.ember"
        minSdk = 26
        targetSdk = 36
        // Version rule, same as TheRealEve: +1 code, +0.1 name, every release.
        versionCode = 9
        versionName = "1.7.1"
        // Phone-only app. x86_64 emulator libs were half the APK wearing a trench coat.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    signingConfigs {
        create("debugConfig") {
            // Stable debug keystore, decoded from the DEBUG_KEYSTORE_BASE64
            // secret by CI. Locally it just needs to exist; see README.
            storeFile = file("${rootDir}/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug { signingConfig = signingConfigs.getByName("debugConfig") }
        release {
            // Signed with the SAME debug keystore as debug builds, so
            // release installs over the top. Signing continuity is the
            // whole point; change this and updates break.
            signingConfig = signingConfigs.getByName("debugConfig")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.litertlm.android)
}
