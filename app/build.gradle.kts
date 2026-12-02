plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// v1.3.1: 고정 서명 키.
// CI(GitHub Actions)가 secret 에서 풀어 놓은 keystore 파일 경로를 SIGNING_KEY_FILE 로 넘겨 줍니다.
// 같은 키로 계속 서명하면 새 버전을 지우지 않고 덮어 설치할 수 있습니다.
// (clean-shield-browser, jini-janggi 와 같은 이름의 환경변수를 씁니다.)
val signingKeyFile: File? = System.getenv("SIGNING_KEY_FILE")
    ?.let { File(it) }
    ?.takeIf { it.isFile }
val hasSigningKey = signingKeyFile != null

android {
    namespace = "com.ryujini.jakolivesubtitle"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ryujini.jakolivesubtitle"
        minSdk = 29
        targetSdk = 34
        versionCode = 11
        versionName = "1.5.0"

        // v1.3.0: Gemini 실시간 자막이 쓰는 Google Gemini 키.
        // 저장소가 공개라 소스에 적지 않고, CI(GitHub Actions)의 secret 을 환경변수로 받아 심습니다.
        // 사용자가 앱의 '고급 설정'에 자기 키를 넣으면 그 키가 우선하고, 비어 있으면 이 내장 키를 씁니다.
        //
        // v1.5.0: 빌드 로그에 키가 들어갔는지만(값이 아니라 길이) 남깁니다. 예전 릴리스 APK 에
        // 내장 키가 비어 있었던 이유를 빌드 로그만 보고 알 수 있게 하기 위해서입니다.
        val geminiApiKey = (System.getenv("GEMINI_API_KEY") ?: "").trim()
        if (geminiApiKey.isBlank()) {
            logger.warn(
                "GEMINI_API_KEY 가 비어 있습니다 — 내장 키 없이 빌드합니다. " +
                    "저장소 Settings > Secrets 의 GEMINI_API_KEY 값을 채운 뒤 다시 빌드하세요."
            )
        } else {
            logger.lifecycle("GEMINI_API_KEY 내장: ${geminiApiKey.length}자")
        }
        buildConfigField(
            "String",
            "GEMINI_API_KEY",
            "\"" + geminiApiKey + "\""
        )

        // Phones only: keeps the bundled sherpa-onnx native libraries from bloating the APK.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        if (hasSigningKey) {
            create("release") {
                storeFile = signingKeyFile
                storePassword = System.getenv("SIGNING_STORE_PASS")
                // 지니장기 쪽 secret 이름(SIGNING_KEY_ALIAS)도 받아 줍니다.
                keyAlias = System.getenv("SIGNING_ALIAS") ?: System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASS")
                // 이 키는 PKCS12 형식입니다(확장자가 .jks 면 JKS).
                storeType = if (signingKeyFile!!.name.endsWith(".jks")) "JKS" else "PKCS12"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 키가 준비되지 않은 로컬 빌드에서는 예전처럼 debug 키로 서명합니다.
            signingConfig = if (hasSigningKey) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    buildFeatures {
        buildConfig = true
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

    testOptions {
        // v1.3.3: GeminiLiveClient uses android.util.Log, and the WebSocket test runs on the JVM.
        unitTests.isReturnDefaultValues = true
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

    // v1.4.0: 화면 자막 OCR. 번들 모델이라 Play 서비스 다운로드 없이 바로 읽습니다.
    // 일본어 모델은 라틴 문자도 함께 인식하므로 영어 자막도 이 모델 하나로 읽습니다.
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")

    // Gemini Live API: a stateful WebSocket that takes 16 kHz PCM and streams text back.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    // Real org.json for the unit tests (the android.jar stub throws / returns defaults).
    testImplementation("org.json:json:20240303")
    // v1.3.3: a real WebSocket server in the test JVM, so the binary-frame handling of
    // GeminiLiveClient is exercised end to end instead of only its JSON parsing.
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
