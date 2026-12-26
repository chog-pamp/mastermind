import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "me.kranium.mastermind"
    compileSdk = 34

    defaultConfig {
        applicationId = "me.kranium.mastermind"
        minSdk = 26
        targetSdk = 34
        versionCode = 24
        versionName = "0.21.0"
    }

    signingConfigs {
        create("release") {
            // CI provides KEYSTORE_PATH/KEYSTORE_PASSWORD/KEY_ALIAS via Actions
            // secrets; locally the committed keystore + env vars are used.
            val storePath = System.getenv("KEYSTORE_PATH")
                ?: "keystore/mastermind-release.keystore"
            val pass = System.getenv("KEYSTORE_PASSWORD") ?: "changeme-local"
            storeFile = rootProject.file(storePath)
            storePassword = pass
            keyAlias = System.getenv("KEY_ALIAS") ?: "mastermind"
            keyPassword = pass
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = JvmTarget.JVM_17.target
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // EXPERIMENTAL shizuku action: Shizuku API (Shevery-compatible).
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // Task 1.5 — QR display/scan rendering (zxing core only; no camera lib —
    // the join path is paste-first this release, camera scan is a TODO).
    implementation("com.google.zxing:core:3.5.3")
    // Task 3.8 — JVM unit tests for the enrolled-identity key parser.
    testImplementation("junit:junit:4.13.2")
}
