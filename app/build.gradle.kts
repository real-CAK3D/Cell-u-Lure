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
        versionCode = 1
        versionName = "0.1.0"
        // Phones only (drops x86 emulator code from the WebRTC library, roughly halving the APK).
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        buildConfigField("String", "SUPABASE_URL", "\"${prop("cly.supabaseUrl")}\"")
        buildConfigField("String", "SUPABASE_ANON_KEY", "\"${prop("cly.supabaseAnonKey")}\"")
    }

    buildFeatures { buildConfig = true }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Sideloaded app: sign release with the debug key unless you add your own keystore.
            signingConfig = signingConfigs.getByName("debug")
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
