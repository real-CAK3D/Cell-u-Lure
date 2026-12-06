plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun prop(name: String): String = (project.findProperty(name) as String?) ?: error("Missing gradle property $name")

android {
    namespace = "com.cellyoulure.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.cellyoulure.app"
        minSdk = 26          // Android 8.0
        targetSdk = 35
        // Each CI build gets a higher versionCode so Android treats it as an update.
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()?.plus(100) ?: 1
        versionName = "0.1.1"
        // Phones only (drops x86 emulator code from the WebRTC library, roughly halving the APK).
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        buildConfigField("String", "SUPABASE_URL", "\"${prop("cly.supabaseUrl")}\"")
        buildConfigField("String", "SUPABASE_ANON_KEY", "\"${prop("cly.supabaseAnonKey")}\"")
    }

    buildFeatures { buildConfig = true }

    // CI passes a stable key through environment variables (see .github/workflows/build-apk.yml).
    val ks = System.getenv("CLY_KEYSTORE")
    signingConfigs {
        if (ks != null) create("cly") {
            storeFile = file(ks)
            storePassword = System.getenv("CLY_STORE_PASSWORD")
            keyAlias = System.getenv("CLY_KEY_ALIAS")
            keyPassword = System.getenv("CLY_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Sideloaded app: use the stable key when CI provides one, otherwise the debug key.
            signingConfig = signingConfigs.findByName("cly") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("io.getstream:stream-webrtc-android:1.3.10")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.core:core-ktx:1.13.1")
}
