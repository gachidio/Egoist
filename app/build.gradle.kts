plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val supportedAbis = listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
val selectedAbi = providers.gradleProperty("egoistAbi").orElse("all").get()
require(selectedAbi == "all" || selectedAbi in supportedAbis) {
    "egoistAbi must be all or one of ${supportedAbis.joinToString()}"
}

android {
    namespace = "com.egoist.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.egoist.app"
        minSdk = 29
        targetSdk = 36
        versionCode = 7
        versionName = "1.2.2"
        ndk.abiFilters += if (selectedAbi == "all") supportedAbis else listOf(selectedAbi)
    }

    buildFeatures.compose = true
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            // The installed 1.0.0 used this identity. The release APK stays non-debuggable.
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    // A smaller distributable in exchange for extracted native libraries on-device.
    packaging.jniLibs.useLegacyPackaging = true
    bundle.language.enableSplit = false
    androidResources.noCompress += listOf("xz", "mp4", "mp3", "flac")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin.compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.2")
    implementation(platform("androidx.compose:compose-bom:2025.08.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.datastore:datastore-preferences:1.1.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    implementation("org.tukaani:xz:1.12")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.32.0")
    testImplementation("org.json:json:20250517")
}
