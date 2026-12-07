import java.util.Properties

/*
 * Cinema VR, for Meta Quest headsets (built for Quest 2, runs on Quest Pro and 3/3S too).
 *
 * A native OpenXR app, not the TV app in a window: a small C++ layer (src/main/cpp) owns the OpenXR session, the EGL
 * context, the eye swapchains and the controllers; everything drawn is Kotlin (GLES 3, the shaders in :core's
 * VrShaders). The menus are Jetpack Compose, drawn into a texture on a floating panel. Video is Media3 ExoPlayer decoding
 * straight into an external texture, so 8K frames are never copied.
 *
 * Its own application id and release asset (cinema-vr.apk), signed with the same key as the TV and phone apps.
 * arm64-v8a only, one APK (no splits), so it installs from a headset browser, SideQuest or adb.
 */
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val keystoreProps = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

/** The TV app's typefaces, copied in at build time so they are not kept twice in git (as the phone app does). */
abstract class SharedFonts : DefaultTask() {
    @get:InputDirectory abstract val tvRes: DirectoryProperty
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction fun copy() {
        val out = outputDir.get().asFile.apply { deleteRecursively(); mkdirs() }
        File(tvRes.get().asFile, "font").listFiles()?.forEach { it.copyTo(File(out, "font/${it.name}")) }
    }
}

val sharedFonts = tasks.register<SharedFonts>("sharedFonts") {
    tvRes.set(rootProject.layout.projectDirectory.dir("app/src/main/res"))
    outputDir.set(layout.buildDirectory.dir("generated/sharedFonts"))
}

androidComponents {
    onVariants { variant -> variant.sources.res?.addGeneratedSourceDirectory(sharedFonts, SharedFonts::outputDir) }
}

android {
    namespace = "com.danielportelabyrne.cinema.vr"
    compileSdk = 36
    ndkVersion = "27.1.12297006"

    androidResources { noCompress += "ttf" }

    defaultConfig {
        applicationId = "com.danielportelabyrne.cinema.vr"
        // Quest 2 runs Android 12 (API 32) or later; Meta's store floor is API 29.
        minSdk = 29
        // Meta's Horizon OS requires target 32 or 34 for some store paths; 34 is accepted for sideloading and current builds.
        targetSdk = 34
        val build = providers.gradleProperty("cinema.versionCode").orNull?.toIntOrNull() ?: 1
        versionCode = build
        versionName = "1.$build"
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild { cmake { arguments += listOf("-DANDROID_STL=c++_shared") } }
    }

    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }

    // Everything in one APK: a headset browser or adb can only install a single file.
    splits { abi { isEnable = false } }

    signingConfigs {
        if (keystoreProps.isNotEmpty()) create("release") {
            storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
            storePassword = keystoreProps.getProperty("storePassword")
            keyAlias = keystoreProps.getProperty("keyAlias")
            keyPassword = keystoreProps.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }

    buildFeatures { compose = true; prefab = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions { jvmTarget = "17" }

    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation(project(":core"))
    // The Khronos OpenXR loader (Apache-2.0); it finds the headset's own runtime.
    implementation("org.khronos.openxr:openxr_loader_for_android:1.1.65")

    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")
    implementation("io.coil-kt:coil-compose:2.7.0")

    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.5.1")
    implementation("androidx.media3:media3-datasource:1.5.1")
    // Audio formats the headset has no decoder for (DTS, TrueHD...), in software; video stays on the hardware decoder.
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.5.0+1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}
