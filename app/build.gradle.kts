plugins {
  alias(libs.plugins.android.application)
}

android {
  namespace = "com.signal.network.pro"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.signal.network.pro.ucuklp"
    minSdk = 21
    targetSdk = 28
    versionCode = 5
    versionName = "2.1"
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

dependencies {
}

val drandiOutputDir = rootProject.layout.projectDirectory.dir("DRANDI")

val copyDebugApkToDrandi = tasks.register<Copy>("copyDebugApkToDrandi") {
  from(layout.buildDirectory.dir("outputs/apk/debug"))
  include("*.apk")
  into(drandiOutputDir)
  rename { "Drandi-TN.apk" }
}

val copyReleaseApkToDrandi = tasks.register<Copy>("copyReleaseApkToDrandi") {
  from(layout.buildDirectory.dir("outputs/apk/release"))
  include("*.apk")
  into(drandiOutputDir)
  rename { "Drandi-TN.apk" }
}

tasks.configureEach {
  if (name == "assembleDebug") {
    finalizedBy(copyDebugApkToDrandi)
  } else if (name == "assembleRelease") {
    finalizedBy(copyReleaseApkToDrandi)
  }
}

