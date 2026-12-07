plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.example.musehub"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.example.musehub"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }
    // Kunci tetap untuk build debug: setiap APK (lokal maupun dari GitHub Actions) memakai
    // tanda tangan yang sama, jadi bisa menimpa versi lama tanpa "package conflicts".
    signingConfigs {
        getByName("debug") {
            storeFile = file("muse-debug.keystore")
            storePassword = "android"
            keyAlias = "musehub"
            keyPassword = "android"
        }
    }
    buildTypes { release { isMinifyEnabled = false } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies { implementation("androidx.webkit:webkit:1.12.1") }
