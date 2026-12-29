import com.android.build.api.variant.impl.VariantOutputImpl

plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.plugin.compose")
  id("org.jetbrains.kotlin.plugin.serialization")
}

android {
  namespace = "com.solomonprime.android"
  compileSdk = 36

  sourceSets {
    getByName("main") {
      assets.directories.add("../../shared/SolomonPrimeKit/Sources/SolomonPrimeKit/Resources")
    }
  }

  defaultConfig {
    applicationId = "com.solomonprime.android"
    minSdk = 24
    targetSdk = 36
    versionCode = 202612280
    versionName = "2026.12.28"
    ndk {
      // Support all major ABIs — native libs are tiny (~47 KB per ABI)
      abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
    }
    buildConfigField("boolean", "EDGE_ROOT_FEATURES_ENABLED_DEFAULT", "false")
  }

  flavorDimensions += "profile"
  productFlavors {
    create("standardRemote") {
      dimension = "profile"
      buildConfigField("boolean", "ROOTED_EDGE_PROFILE", "false")
      buildConfigField("String", "PROFILE_ID", "\"standard_remote\"")
    }
    create("rootedEdge") {
      dimension = "profile"
      buildConfigField("boolean", "ROOTED_EDGE_PROFILE", "true")
      buildConfigField("String", "PROFILE_ID", "\"rooted_edge\"")
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      buildConfigField("boolean", "ALLOW_LOOPBACK_CLEARTEXT", "false")
    }
    debug {
      isMinifyEnabled = false
      buildConfigField("boolean", "ALLOW_LOOPBACK_CLEARTEXT", "true")
    }
  }

  buildFeatures {
    compose = true
    buildConfig = true
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  packaging {
    resources {
      excludes += setOf(
        "/META-INF/{AL2.0,LGPL2.1}",
        "/META-INF/*.version",
        "/META-INF/LICENSE*.txt",
        "DebugProbesKt.bin",
        "kotlin-tooling-metadata.json",
      )
    }
  }

  lint {
    disable += setOf(
      "AndroidGradlePluginVersion",
      "GradleDependency",
      "IconLauncherShape",
      "NewerVersionAvailable",
      "OldTargetApi",
    )
    warningsAsErrors = true
  }

  testOptions {
    unitTests.isIncludeAndroidResources = true
  }
}

androidComponents {
  onVariants { variant ->
    variant.outputs
      .filterIsInstance<VariantOutputImpl>()
      .forEach { output ->
        val versionName = output.versionName.orNull ?: "0"
        val flavor = variant.flavorName?.takeIf { it.isNotBlank() } ?: "default"
        val buildType = variant.buildType ?: "debug"
        output.outputFileName = "solomonprime-${flavor}-${versionName}-${buildType}.apk"
      }
  }
}

kotlin {
  compilerOptions {
    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    allWarningsAsErrors.set(true)
  }
}

dependencies {
  val composeBom = platform("androidx.compose:compose-bom:2026.02.00")
  implementation(composeBom)
  androidTestImplementation(composeBom)

  implementation("androidx.core:core-ktx:1.17.0")
  implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
  implementation("androidx.activity:activity-compose:1.12.2")
  implementation("androidx.webkit:webkit:1.15.0")

  // Foldable / hinge posture adaptation (tabletop / flex / open layout)
  implementation("androidx.window:window:1.3.0")
  // Android Auto Car App Library (IOT template over phone internet / Tailscale VPN)
  implementation("androidx.car.app:app:1.4.0")
  implementation("com.google.guava:guava:33.3.1-android")
  // Boot-persistent periodic telemetry sync alongside foreground service
  implementation("androidx.work:work-runtime-ktx:2.10.0")

  // Scoped allowlisted root IPC (strictly gated behind EDGE_ROOT_FEATURES_ENABLED=false default)
  implementation("com.github.topjohnwu.libsu:core:6.0.0")
  implementation("com.github.topjohnwu.libsu:service:6.0.0")

  implementation("androidx.compose.ui:ui")
  implementation("androidx.compose.ui:ui-tooling-preview")
  implementation("androidx.compose.material3:material3")
  implementation("androidx.compose.material:material-icons-extended")
  implementation("androidx.navigation:navigation-compose:2.9.7")

  debugImplementation("androidx.compose.ui:ui-tooling")

  // Material Components (XML theme + resources)
  implementation("com.google.android.material:material:1.13.0")

  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
  implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.10.0")

  implementation("androidx.security:security-crypto:1.1.0")
  implementation("androidx.exifinterface:exifinterface:1.4.2")
  implementation("com.squareup.okhttp3:okhttp:5.3.2")
  implementation("org.bouncycastle:bcprov-jdk18on:1.83")
  implementation("org.commonmark:commonmark:0.27.1")
  implementation("org.commonmark:commonmark-ext-autolink:0.27.1")
  implementation("org.commonmark:commonmark-ext-gfm-strikethrough:0.27.1")
  implementation("org.commonmark:commonmark-ext-gfm-tables:0.27.1")
  implementation("org.commonmark:commonmark-ext-task-list-items:0.27.1")

  // Google AI Edge SDK for on-device Gemini Nano
  implementation("com.google.ai.client.generativeai:generativeai:0.9.0")

  // CameraX (opt-in snapshot/vision hook, approval-gated)
  implementation("androidx.camera:camera-core:1.5.2")
  implementation("androidx.camera:camera-camera2:1.5.2")
  implementation("androidx.camera:camera-lifecycle:1.5.2")
  implementation("androidx.camera:camera-video:1.5.2")
  implementation("androidx.camera:camera-view:1.5.2")
  implementation("com.journeyapps:zxing-android-embedded:4.3.0")

  // Unicast DNS-SD (Wide-Area Bonjour) for tailnet discovery domains
  implementation("dnsjava:dnsjava:3.6.4")

  testImplementation("junit:junit:4.13.2")
  testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
  testImplementation("io.kotest:kotest-runner-junit5-jvm:6.1.3")
  testImplementation("io.kotest:kotest-assertions-core-jvm:6.1.3")
  testImplementation("com.squareup.okhttp3:mockwebserver:5.3.2")
  testImplementation("org.robolectric:robolectric:4.16.1")
  testRuntimeOnly("org.junit.vintage:junit-vintage-engine:6.0.2")
}

tasks.withType<Test>().configureEach {
  useJUnitPlatform()
}
