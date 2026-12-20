import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.gms.google-services")
}

val localProperties = Properties()
val localPropertiesFile = rootProject.file("local.properties")
if (localPropertiesFile.exists()) {
    localProperties.load(localPropertiesFile.inputStream())
}
fun secret(key: String): String = localProperties.getProperty(key) ?: "MISSING_${key}_SET_IN_LOCAL_PROPERTIES"

android {
    namespace = "com.moonlight.matrixmessenger"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.moonlight.matrixmessenger"
        minSdk = 21
        targetSdk = 34
        // Each GitHub build gets the next number, so the app can tell when a newer one exists.
        val build = (System.getenv("BUILD_NUMBER") ?: "1").toInt()
        versionCode = build
        versionName = "3.0.$build"

    }

    buildFeatures {
        buildConfig = true
    }

    // One permanent key for every build (from the MATRIX_KEYSTORE secret on GitHub), so updates
    // install over the old app and keep your login. Without it, Android's default debug key is used.
    val keystorePath = System.getenv("KEYSTORE_FILE")
    signingConfigs {
        if (keystorePath != null && file(keystorePath).exists()) {
            create("matrix") {
                storeFile = file(keystorePath)
                storePassword = "matrixmessenger"
                keyAlias = "matrix"
                keyPassword = "matrixmessenger"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("matrix")?.let { signingConfig = it }
        }
        debug {
            signingConfigs.findByName("matrix")?.let { signingConfig = it }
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
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.6.2")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    // XZ / LZMA2: "ultra" compression for backups
    implementation("org.tukaani:xz:1.9")
    implementation("com.github.bumptech.glide:glide:4.16.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.infobip:google-webrtc:1.0.39079")
    implementation("androidx.credentials:credentials:1.2.2")
    implementation("androidx.credentials:credentials-play-services-auth:1.2.2")
    // Push notifications (Google's push service wakes the app; no message content goes through Google)
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-messaging")
    // Video playback (mp4, mkv, webm, mov, 3gp, avi, flv, ts...)
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-ui:1.3.1")
}
