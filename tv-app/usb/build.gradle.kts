plugins { id("com.android.library") }

android {
    namespace = "wireless.usb"
    compileSdk = 37
    ndkVersion = "28.2.13676358"
    defaultConfig {
        minSdk = 31
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
    }
    externalNativeBuild { ndkBuild { path = file("src/main/jni/Android.mk") } }
}

dependencies { testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.4.21") }
