plugins { id("com.android.library") }

android {
    namespace = "wireless.control"
    compileSdk = 37
    defaultConfig {
        minSdk = 31
        // The TLS check on the TV is a bare Instrumentation: no screen and no test libraries.
        testInstrumentationRunner = "wireless.control.TlsProbe"
    }
}

dependencies {
    api(project(":usb"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.4.21")
}

// pc-app's interop test starts InteropServer with the classpath the unit tests ran with.
tasks.withType<Test>().configureEach {
    val list = layout.buildDirectory.file("$name.classpath")
    doFirst { list.get().asFile.writeText((this as Test).classpath.asPath) }
}
