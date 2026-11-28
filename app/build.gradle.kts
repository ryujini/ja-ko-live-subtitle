plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ryujini.jakolivesubtitle"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ryujini.jakolivesubtitle"
        minSdk = 29
        targetSdk = 34
        versionCode = 3
        versionName = "1.2.0"

        // Phones only: keeps the bundled sherpa-onnx native libraries from bloating the APK.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Key-free on-device speech recognition: sherpa-onnx (SenseVoiceSmall int8 + Silero VAD).
    // The official AAR is bundled in app/libs so the CI build needs no extra download step.
    implementation(files("libs/sherpa-onnx-1.13.8.aar"))

    // On-device Japanese -> Korean translation
    implementation("com.google.mlkit:translate:17.0.3")
}
