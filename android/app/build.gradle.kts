plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.dagger.hilt.android")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.bubu.agentworkspace"
    compileSdk = 35

    defaultConfig {
        // Package name TETAP — jangan ganti, supaya update APK
        // v1 -> v2 -> v3 tidak dianggap aplikasi beda.
        applicationId = "com.bubu.agentworkspace"
        minSdk = 31
        targetSdk = 35
        versionCode = 27 // v1.7.9 konsultasi Carbon low: @all guard, batas tahap parser, strip DELEGASI, WebView scroll/telemetri/submit ulang (15 Des 2026)
        versionName = "1.7.9"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    val customDebugKeystore = System.getenv("DEBUG_KEYSTORE_PATH")
        ?.takeIf { it.isNotBlank() }
        ?.let { file(it) }
        ?.takeIf { it.exists() && it.length() > 0L }
    val customDebugStorePass = System.getenv("DEBUG_KEYSTORE_PASSWORD")
        ?.takeIf { it.isNotBlank() }

    signingConfigs {
        // NOTE: hanya ubah SigningConfig "debug" bawaan AGP bila file keystore
        // custom benar-benar ada (> 0 byte) dan password tersedia. Bila kosong
        // (fork / PR / build lokal), debug key bawaan AGP tetap utuh.
        if (customDebugKeystore != null && customDebugStorePass != null) {
            getByName("debug") {
                storeFile = customDebugKeystore
                storePassword = customDebugStorePass
                keyAlias = System.getenv("DEBUG_KEY_ALIAS")
                keyPassword = System.getenv("DEBUG_KEY_PASSWORD")
                storeType = "pkcs12"
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            if (customDebugKeystore != null && customDebugStorePass != null) {
                signingConfig = signingConfigs.getByName("debug")
            }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Signing release diisi dari GitHub Secrets di CI,
            // memakai keystore yang SAMA untuk v1/v2/v3.
            // Lihat docs/06-signing-key-policy.md
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
    // composeOptions dihapus: plugin compose Kotlin 2.0 mengatur
    // versi compiler-nya sendiri, nilai lama 1.7.1 tidak dipakai lagi.
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.5")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    // NOTE (11 Des 2026, run 4): Theme.Material3.DayNight.NoActionBar
    // dan attr colorPrimary BUKAN dari compose-material3 — keduanya
    // dari library View-system Material Components. Tanpa ini AAPT2
    // gagal: "resource style/Theme.Material3.DayNight.NoActionBar
    // not found" + "attr/colorPrimary not found".
    implementation("com.google.android.material:material:1.12.0")
    // Icons.Filled.* used by MainActivity bottom nav
    implementation("androidx.compose.material:material-icons-extended:1.7.0")
    implementation("androidx.navigation:navigation-compose:2.7.7")
    // hiltViewModel() used by MainActivity
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // App lock (docs/11): BiometricPrompt (fingerprint / face, with
    // device PIN-pattern-password fallback via DEVICE_CREDENTIAL).
    implementation("androidx.biometric:biometric:1.1.0")

    // Phase 3 Multi-Account WebView Automation: ProfileStore + WebViewCompat
    // per-agent isolated cookies, WebStorage, and cache directories.
    implementation("androidx.webkit:webkit:1.12.1")

    // Enterprise v1.5: QR generation for LAN sync offer codes.
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    // Room (Solo Mode — SQLite lokal)
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // Hilt (DI)
    implementation("com.google.dagger:hilt-android:2.52")
    ksp("com.google.dagger:hilt-compiler:2.52")

    // WorkManager (Solo Mode — FIFO queue worker + morning-briefing worker)
    implementation("androidx.work:work-runtime-ktx:2.9.0")

    // Hilt + WorkManager (lets QueueWorker / BriefingWorker receive DAOs)
    // NOTE (11 Des 2026, run 3): "androidx.hilt:hilt-workmanager:1.2.0"
    // TIDAK ADA di Maven — nama artifact yang benar adalah hilt-work.
    implementation("androidx.hilt:hilt-work:1.2.0")
    ksp("androidx.hilt:hilt-compiler:1.2.0")

    // Coroutines + Retrofit (Remote Mode)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.retrofit2:retrofit:2.11.0")
    implementation("com.squareup.retrofit2:converter-gson:2.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
