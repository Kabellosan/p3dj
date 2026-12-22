plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.kabellosan.p3dj"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.kabellosan.radiodj"   // fixed for good after the first Play upload; the code keeps its old package name
        minSdk = 26
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = (System.getenv("VERSION_CODE") ?: "1").toInt()
        versionName = "1.0." + (System.getenv("VERSION_CODE") ?: "1")
    }

    signingConfigs {
        create("release") {
            val ks = System.getenv("P3DJ_KEYSTORE")
            if (ks != null) {
                storeFile = file(ks)
                storePassword = System.getenv("P3DJ_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("P3DJ_KEY_ALIAS") ?: "upload"
                keyPassword = System.getenv("P3DJ_KEY_PASSWORD") ?: System.getenv("P3DJ_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (System.getenv("P3DJ_KEYSTORE") != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    val media3 = "1.10.0"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-session:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation(files("libs/spotify-app-remote-release-0.8.0.aar"))   // github.com/spotify/android-sdk, Apache 2.0
    implementation("com.google.code.gson:gson:2.11.0")                    // used by it
    implementation("com.google.ai.edge.litert:litert:1.4.1")              // runs the sound recogniser that hears the hosts
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("com.google.guava:guava:33.3.1-android")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.9.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    testImplementation("org.json:json:20240303")
}
