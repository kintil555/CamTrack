import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// CI passes -PappVersionCode=<run number> -PappVersionName=1.0.<run number>
val appVersionCode = (project.findProperty("appVersionCode") as String?)?.toInt() ?: 1
val appVersionName = (project.findProperty("appVersionName") as String?) ?: "1.0.0"
val ksFile: String? = System.getenv("KEYSTORE_FILE")

android {
    namespace = "com.kintil555.camtrack"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kintil555.camtrack"
        minSdk = 29
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
    }

    signingConfigs {
        // Stable key so in-app updates install over older builds. Only set up when the CI
        // secrets (or a local KEYSTORE_FILE) are present; otherwise Gradle's debug key is used.
        if (ksFile != null) {
            create("shared") {
                val pass = System.getenv("KEYSTORE_PASSWORD")
                storeFile = file(ksFile)
                storePassword = pass
                keyAlias = System.getenv("KEYSTORE_ALIAS") ?: "camtrack"
                keyPassword = pass
            }
        }
    }

    buildTypes {
        debug {
            signingConfigs.findByName("shared")?.let { signingConfig = it }
        }
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("shared")?.let { signingConfig = it }
        }
    }

    // The Blender add-on is bundled into the app so it can be exported as a zip.
    sourceSets {
        getByName("main").assets.srcDir("../blender")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    val camerax = "1.4.2"

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    implementation(platform("androidx.compose:compose-bom:2025.08.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    implementation("com.google.ar:core:1.46.0")

    // On-device pose detection for the Mocap (beta) feature.
    implementation("com.google.mediapipe:tasks-vision:0.10.21")
}
