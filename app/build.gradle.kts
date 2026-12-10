import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
}

val localProperties =
  Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
  }

/** A build setting from local.properties, or from an environment variable on a build server. */
fun setting(property: String, environment: String, default: String = ""): String =
  localProperties.getProperty(property) ?: System.getenv(environment) ?: default

// The Web client ID from Google Cloud. Not secret.
val googleWebClientId = setting("orchestrator.googleWebClientId", "ORCHESTRATOR_GOOGLE_WEB_CLIENT_ID")

// Where release builds find the hosted API.
val releaseApiBaseUrl =
  setting(
    "orchestrator.apiBaseUrl",
    "ORCHESTRATOR_API_BASE_URL",
    "https://orchestrator-api-nca1.onrender.com/",
  )

// The release signing key. Never in the repository: kept outside it and in GitHub secrets.
val releaseKeystore = setting("orchestrator.keystoreFile", "ORCHESTRATOR_KEYSTORE_FILE")

android {
  namespace = "com.orchestrator.app"
  compileSdk = 37
  defaultConfig {
    applicationId = "com.orchestrator.app"
    minSdk = 24
    targetSdk = 37
    versionCode = 1
    versionName = "1.0.0"
    buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"$googleWebClientId\"")
  }

  signingConfigs {
    if (releaseKeystore.isNotEmpty()) {
      create("release") {
        storeFile = file(releaseKeystore)
        storePassword = setting("orchestrator.keystorePassword", "ORCHESTRATOR_KEYSTORE_PASSWORD")
        keyAlias = setting("orchestrator.keyAlias", "ORCHESTRATOR_KEY_ALIAS", "orchestrator")
        keyPassword = setting("orchestrator.keyPassword", "ORCHESTRATOR_KEY_PASSWORD")
      }
    }
  }

  buildTypes {
    debug {
      // The emulator's address for this computer. Plain HTTP is allowed for this address only.
      buildConfigField("String", "API_BASE_URL", "\"http://10.0.2.2:8000/\"")
    }
    release {
      buildConfigField("String", "API_BASE_URL", "\"$releaseApiBaseUrl\"")
      signingConfigs.findByName("release")?.let { signingConfig = it }
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    }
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

  // Compose
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.material.icons.extended)
  // Networking
  implementation(libs.retrofit)
  implementation(libs.retrofit.converter.serialization)
  implementation(libs.okhttp)
  implementation(libs.kotlinx.serialization.json)

  // Google sign-in
  implementation(libs.androidx.credentials)
  implementation(libs.androidx.credentials.play.services)
  implementation(libs.google.id)

  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  // Instrumented tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Local tests: jUnit, coroutines, Android runner
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.okhttp.mockwebserver)

  // Instrumented tests: jUnit rules and runners
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)

  // Navigation
  implementation(libs.androidx.navigation3.ui)
  implementation(libs.androidx.navigation3.runtime)
  implementation(libs.androidx.lifecycle.viewmodel.navigation3)
}
