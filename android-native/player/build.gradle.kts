plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "com.mdblisthub.tv.player"
    compileSdk = libs.versions.compileSdk.get().toInt()
    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        // The buffer budget is chosen from `Runtime.maxMemory()` and
        // `ActivityManager.MemoryInfo`, neither of which a JVM test can
        // produce a truthful answer for. The numbers that decide whether a box
        // stutters only exist on a box.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
    buildFeatures { compose = true }
}

dependencies {
    api(projects.core.model)
    // The only module that sees ExoPlayer. Everything upstream talks to the
    // engine through `PlaybackController`, so swapping the backend never
    // reaches the screens — which is what made this migration off mpv (and
    // off libVLC before it) a change to this module alone.
    api(libs.media3.exoplayer)
    api(libs.media3.ui)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.exoplayer.dash)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.media3.database)

    // The app packages this AAR. Device tests run in a separate APK and
    // need the same native decoders to test DTS-HD playback.
    val ffmpeg = files("libs/media3-decoder-ffmpeg-1.11.0.aar")
    compileOnly(ffmpeg)
    androidTestImplementation(ffmpeg)

    // `api`, not `implementation`: `PlaybackController` takes a `Call.Factory`
    // so the app can hand it the client whose connection pool the mirror probe
    // already warmed — that type has to be visible to whoever constructs it.
    api(libs.okhttp)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.foundation)
    implementation(libs.compose.ui)
    implementation(libs.androidx.core.ktx)
    implementation(libs.coroutines.android)
    testImplementation(libs.junit)
    androidTestImplementation(libs.junit)
    // The real playback client rather than a copy of its settings: its timeouts
    // and protocols are part of what `StallLabDeviceTest` is measuring.
    androidTestImplementation(projects.core.network)
    androidTestImplementation(projects.torrent)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}
