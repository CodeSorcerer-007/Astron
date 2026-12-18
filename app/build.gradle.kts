plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.ksp)
  alias(libs.plugins.hilt.android)
  alias(libs.plugins.room)
}

android {
    namespace = "com.astron.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.astron.app"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            val ksPath = providers.environmentVariable("ASTRON_KEYSTORE_PATH").orNull
                ?: providers.gradleProperty("astron.keystorePath").orNull
            val ksPass = providers.environmentVariable("ASTRON_KEYSTORE_PASSWORD").orNull
                ?: providers.gradleProperty("astron.keystorePassword").orNull
            val ksAlias = providers.environmentVariable("ASTRON_KEY_ALIAS").orNull
                ?: providers.gradleProperty("astron.keyAlias").orNull
            val ksKeyPass = providers.environmentVariable("ASTRON_KEY_PASSWORD").orNull
                ?: providers.gradleProperty("astron.keyPassword").orNull
            if (!ksPath.isNullOrBlank() && file(ksPath).exists() && !ksPass.isNullOrBlank() && !ksAlias.isNullOrBlank()) {
                storeFile = file(ksPath)
                storePassword = ksPass
                keyAlias = ksAlias
                keyPassword = ksKeyPass ?: ksPass
            }
        }
    }

    buildTypes {
        release {
            val releaseSigning = signingConfigs.getByName("release")
            val allowUnsignedRelease = providers.gradleProperty("astron.allowUnsignedRelease")
                .map { it.toBoolean() }
                .getOrElse(false)
            val requestingReleaseBuild = gradle.startParameter.taskNames.any {
                it.contains("release", ignoreCase = true)
            }
            if (releaseSigning.storeFile != null) {
                signingConfig = releaseSigning
            } else if (!allowUnsignedRelease && requestingReleaseBuild) {
                throw org.gradle.api.GradleException(
                    "Release signing credentials are missing. Provide ASTRON_KEYSTORE_PATH / " +
                        "ASTRON_KEYSTORE_PASSWORD / ASTRON_KEY_ALIAS / ASTRON_KEY_PASSWORD " +
                        "(or pass -Pastron.allowUnsignedRelease=true for unsigned CI verification)."
                )
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkDependencies = false
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
      compose = true
      aidl = false
      buildConfig = true
      shaders = false
    }

    packaging {
      resources {
        excludes += "/META-INF/{AL2.0,LGPL2.1}"
      }
    }

    testOptions {
      unitTests.isReturnDefaultValues = true
    }

    room {
        schemaDirectory("$projectDir/schemas")
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)

  // Arch Components
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)

  // Compose & Material 3
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.material.icons.extended)

  // Serialization & DataStore
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.androidx.datastore.preferences)

  // QR & Visual Code Generation
  implementation(libs.zxing.core)

  // CameraX for Light Drop & QR Scanner
  implementation(libs.androidx.camera.core)
  implementation(libs.androidx.camera.camera2)
  implementation(libs.androidx.camera.lifecycle)
  implementation(libs.androidx.camera.view)

  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  // Instrumented tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Local tests: jUnit, coroutines, Android runner
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)

  // Instrumented tests: jUnit rules and runners
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)

  // Dependency Injection (Hilt)
  implementation(libs.hilt.android)
  ksp(libs.hilt.compiler)
  implementation(libs.hilt.navigation.compose)

  // Permissions (Accompanist)
  implementation(libs.accompanist.permissions)

  // Room — crash-safe transfer state persistence
  implementation(libs.androidx.room.runtime)
  implementation(libs.androidx.room.ktx)
  ksp(libs.androidx.room.compiler)

  // Coil — image thumbnails & previews
  implementation(libs.coil.compose)
  implementation(libs.coil.video)

  // Media3 (ExoPlayer) — video preview
  implementation(libs.androidx.media3.exoplayer)
  implementation(libs.androidx.media3.ui)

  // OkHttp — internet relay WebSocket transport
  implementation(libs.okhttp)
}
