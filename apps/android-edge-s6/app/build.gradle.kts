plugins {
  id("com.android.application")
}

// Lightweight full-hardware peripheral edge agent (v0.2.0-api24) for Android 7.0+ (API 24+).
// Runs cleanly on both Samsung Galaxy S6 (SM-G920T, API 24, 3GB RAM, IR + Barometer + HRM)
// and ASUS ZenFone 5Z (ASUS_Z01RD, API 29, 5.7GB RAM, IPS LCD HUD + NFC + BLE + 5GHz Wi-Fi).
android {
  namespace = "com.solomonprime.edge.s6"
  compileSdk = 34

  defaultConfig {
    applicationId = "com.solomonprime.edge.s6"
    minSdk = 24
    targetSdk = 34
    versionCode = 3
    versionName = "0.3.0-api24"
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

kotlin {
  compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
  }
}

dependencies {
  // OkHttp 4.12.x supports Android 5.0+ (API 21+) with explicit TLS 1.2 ConnectionSpec on API 24
  implementation("com.squareup.okhttp3:okhttp:4.12.0")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
  testImplementation("junit:junit:4.13.2")
}
