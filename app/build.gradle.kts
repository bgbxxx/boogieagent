import java.util.concurrent.TimeUnit
import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun getBuildNumber(): String {
    val runNum = System.getenv("GITHUB_RUN_NUMBER")?.trim().orEmpty()
    return if (runNum.isNotEmpty() && runNum.all { it.isDigit() }) runNum else "local"
}

fun getShortCommitHash(): String {
    val envSha = System.getenv("GITHUB_SHA")
    if (!envSha.isNullOrBlank() && envSha.length >= 7) {
        return envSha.substring(0, 7)
    }
    return try {
        val process = ProcessBuilder("git", "rev-parse", "--short=7", "HEAD").start()
        val hash = process.inputStream.bufferedReader().use { it.readText().trim() }
        val finished = process.waitFor(3, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            "local"
        } else if (process.exitValue() == 0 && hash.isNotEmpty()) {
            hash
        } else {
            "local"
        }
    } catch (e: Exception) {
        "local"
    }
}

fun encodeBootstrapKeys(): String {
    val raw = System.getenv("NIOBI_BOOTSTRAP_KEYS")?.trim().orEmpty()
    if (raw.isEmpty()) return ""
    val mask = byteArrayOf(0x4E, 0x69, 0x6F, 0x62, 0x69, 0x31, 0x36)
    val bytes = raw.toByteArray(Charsets.UTF_8)
    val out = ByteArray(bytes.size) { i -> (bytes[i].toInt() xor mask[i % mask.size].toInt()).toByte() }
    return Base64.getEncoder().encodeToString(out)
}

android {
    namespace = "com.boogie.agent"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.boogie.agent"
        minSdk = 29
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1)
        versionName = "2.2.${getShortCommitHash()}#${getBuildNumber()}"
        buildConfigField("String", "BOOTSTRAP_KEYS_ENC", "\"${encodeBootstrapKeys()}\"")
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        create("release") {
            val ksPath = System.getenv("NIOBI_KEYSTORE_FILE")?.trim().orEmpty()
            val ksFile = if (ksPath.isNotEmpty()) file(ksPath) else file("release.p12")
            if (ksFile.exists()) {
                storeFile = ksFile
                storeType = "PKCS12"
                storePassword = System.getenv("NIOBI_KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("NIOBI_KEY_ALIAS") ?: "niobi"
                keyPassword = System.getenv("NIOBI_KEYSTORE_PASSWORD") ?: ""
            }
        }
    }
    buildFeatures {
        buildConfig = true
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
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
