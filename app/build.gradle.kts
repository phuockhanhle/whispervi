plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Releases must all be signed with the same key, or updates will not install.
val releaseKey: String? = System.getenv("WHISPERVI_KEYSTORE")

android {
    namespace = "com.phuockhanhle.whispervi"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.phuockhanhle.whispervi"
        minSdk = 30
        targetSdk = 35
        versionCode = 3
        versionName = "0.3.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The S25 is arm64. x86_64 is for the emulator tests.
        ndk { abiFilters += (findProperty("abi") as String? ?: "arm64-v8a") }
    }

    signingConfigs {
        if (releaseKey != null) {
            create("release") {
                storeFile = file(releaseKey)
                storePassword = System.getenv("WHISPERVI_KEYSTORE_PASSWORD")
                keyAlias = "whispervi"
                keyPassword = System.getenv("WHISPERVI_KEYSTORE_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    // Both speech libraries ship an x86 libonnxruntime.so. Neither is used.
    packaging { jniLibs { excludes += listOf("lib/x86/**", "lib/armeabi-v7a/**") } }
}

dependencies {
    implementation(project(":core"))
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.28.0")
    // Statically linked, so it cannot clash with the ONNX Runtime above.
    implementation("k2fsa:sherpa-onnx-static-link-onnxruntime:2.0.4@aar")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
