import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The release key stays outside the project (tools/new-signing-key.ps1) and is only
// read when a release is asked for. There is no fallback to the debug key.
val signingDir = System.getenv("WIRELESS_SIGNING_DIR") ?: "${System.getenv("USERPROFILE")}/.wireless-signing"
val signingFile = File(signingDir, "signing.properties")
val releaseAsked = gradle.startParameter.taskNames.any {
    val name = it.substringAfterLast(':')
    name == "assemble" || name == "build" ||
        ("Release" in name && listOf("assemble", "bundle", "package", "install").any(name::startsWith))
}
val releaseKey = if (releaseAsked && signingFile.isFile) {
    Properties().apply { signingFile.reader().use { load(it) } }
} else {
    null
}
gradle.taskGraph.whenReady {
    val packaging = allTasks.any { it.project == project && (it.name == "packageRelease" || it.name == "packageReleaseBundle") }
    if (packaging && releaseKey == null) {
        throw GradleException("No signing key for the release: run tools/new-signing-key.ps1 first, then ask for assembleRelease by its full name.")
    }
}

android {
    namespace = "wireless.tv"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "wireless.tv"
        minSdk = 31
        targetSdk = 35
        versionCode = 6
        versionName = "1.0.1"
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
    }
    signingConfigs {
        if (releaseKey != null) {
            create("release") {
                storeFile = file(releaseKey.getProperty("storeFile"))
                storePassword = releaseKey.getProperty("password")
                keyAlias = releaseKey.getProperty("keyAlias")
                keyPassword = releaseKey.getProperty("password")
            }
        }
    }
    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.findByName("release")
        }
        // The release code, shrunk, under the key of the copy already on the TV: it updates in place
        // and keeps the pairing.
        create("tuned") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            matchingFallbacks += "release"
        }
        // The screen with example data, installable beside the real app.
        create("preview") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".preview"
            matchingFallbacks += "debug"
        }
    }
    sourceSets {
        getByName("preview").kotlin.directories.add("src/fake/kotlin")
        getByName("test").kotlin.directories.add("src/fake/kotlin")
    }
    testOptions { unitTests { isIncludeAndroidResources = true } }
    buildFeatures { compose = true }
}

dependencies {
    implementation(project(":control"))
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.tv:tv-material:1.1.0")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.datastore:datastore-preferences:1.3.0")
    testImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.4.21")
    testImplementation("org.robolectric:robolectric:4.18.1")
}
