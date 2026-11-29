plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun getShortCommitHash(): String {
    val envSha = System.getenv("GITHUB_SHA")
    if (!envSha.isNullOrBlank() && envSha.length >= 7) {
        return envSha.substring(0, 7)
    }
    return try {
        val process = ProcessBuilder("git", "rev-parse", "--short=7", "HEAD").start()
        process.inputStream.bufferedReader().readText().trim().ifEmpty { "local" }
    } catch (e: Exception) {
        "local"
    }
}

android {
    namespace = "com.boogie.agent"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.boogie.agent"
        minSdk = 29
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1)
        versionName = "1.3.${getShortCommitHash()}-beta"
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
