plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.manhwa.reader"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.manhwa.reader"
        minSdk = 24
        targetSdk = 34
        versionCode = 12
        versionName = "1.12"
        // App name shown on the phone: "Manhwa Reader v1.8"
        manifestPlaceholders["appLabel"] = "Manhwa Reader v$versionName"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.core:core-ktx:1.13.1")
}
