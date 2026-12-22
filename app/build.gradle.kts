plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// F-Droid build switch: -Pfdroid=true compiles the self-updater out.
// F-Droid updates its own apps; an app sneaking updates around the
// store gets shown the door. A product flavor would do the same job
// while renaming every CI output path, so no.
val fdroidBuild = (project.findProperty("fdroid") as String?)?.toBoolean() ?: false

android {
    namespace = "com.lilithivey.ember"
    compileSdk { version = release(36) { minorApiLevel = 1 } }

    defaultConfig {
        applicationId = "com.lilithivey.ember"
        minSdk = 26
        targetSdk = 36
        // Version rule, same as TheRealEve: +1 code, +0.1 name, every release.
        versionCode = 16
        versionName = "2.1.2"
        // CI embeds its run number so the updater can tell which
        // release this build IS. Tags are v<run number>, versionCode
        // is a different counter, and comparing them directly would
        // "find" an update forever. Local builds get 0 and the
        // updater falls back to dates like a peasant.
        buildConfigField("boolean", "SELF_UPDATE", (!fdroidBuild).toString())
        // Manifest placeholder: GitHub build asks to install its own
        // updates, F-Droid build asks for INTERNET twice and behaves.
        manifestPlaceholders["installPackagesPermission"] =
            if (fdroidBuild) "android.permission.INTERNET"
            else "android.permission.REQUEST_INSTALL_PACKAGES"
        buildConfigField(
            "int", "BUILD_RUN",
            (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0).toString()
        )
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
        // Signing only when the keystore actually exists. CI decodes
        // it from a secret; F-Droid's build server does not have it
        // and signs with their own key, and a build that demands a
        // missing file helps nobody.
        val hasKeystore = file("${rootDir}/debug.keystore").exists()
        debug { if (hasKeystore) signingConfig = signingConfigs.getByName("debugConfig") }
        release {
            // Signed with the SAME debug keystore as debug builds, so
            // release installs over the top. Signing continuity is the
            // whole point; change this and updates break.
            if (hasKeystore) signingConfig = signingConfigs.getByName("debugConfig")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    packaging {
        jniLibs {
            // sherpa-onnx ships c-api/cxx-api libs the Kotlin API never
            // loads (OfflineRecognizer loads sherpa-onnx-jni, which
            // links onnxruntime only — verified DT_NEEDED). ~4.9 MB
            // of arm64 furniture nobody sits on. The remaining bulk
            // is libonnxruntime itself; that one earns its rent.
            excludes += listOf(
                "**/libsherpa-onnx-c-api.so",
                "**/libsherpa-onnx-cxx-api.so"
            )
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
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
    implementation(libs.sherpa.onnx)
    // JVM tests only. Android's org.json stub is not an actual JSON parser.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

