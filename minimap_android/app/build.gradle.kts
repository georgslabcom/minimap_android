plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// the minimap C driver is compiled from the minimap project, not copied
val minimapCDir: File = rootProject.file(providers.gradleProperty("minimapCDir").getOrElse("../minimap/c"))
if (!File(minimapCDir, "minimap.h").exists()) {
    throw GradleException("minimap C driver not found in $minimapCDir (set minimapCDir in gradle.properties)")
}

android {
    namespace = "minimap.android"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "minimap.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 46
        versionName = "0.46a"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += "-DMINIMAP_C_DIR=${minimapCDir.canonicalPath}"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            // the native part finds fields of AppState and TrafficEvent by their names: with
            // minify they would need keep rules
            isMinifyEnabled = false
            // signed with the debug key, so the APK can be installed directly
            signingConfig = signingConfigs.getByName("debug")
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

// The boundary between Kotlin and C is tested on the PC, among the unit tests (NativeTest):
// the CMake project of the host test builds the native library for the PC, under the
// sanitizers, and the tests load it from there. Needs cmake, gcc and the map below.
val hostDir: File = rootProject.file("build/host")
val testMap: File = rootProject.file(
    providers.gradleProperty("minimapTestMap").getOrElse("$minimapCDir/../maps/germany/mmap/hamburg.mmap"))

val hostConfigure by tasks.registering(Exec::class) {
    environment("JAVA_HOME", System.getProperty("java.home"))       // for jni.h
    commandLine("cmake", "-S", rootProject.file("tests/host").path, "-B", hostDir.path,
                "-DMINIMAP_C_DIR=${minimapCDir.canonicalPath}")
}
val hostNativeLib by tasks.registering(Exec::class) {
    dependsOn(hostConfigure)
    commandLine("cmake", "--build", hostDir.path, "--target", "minimap_app")
}
tasks.withType<Test>().configureEach {
    dependsOn(hostNativeLib)
    inputs.dir(rootProject.file("app/src/main/cpp"))                // run again when the C side changes
    inputs.dir(minimapCDir)
    systemProperty("java.library.path", hostDir.path)
    systemProperty("minimap.testMap", testMap.canonicalPath)
    // The address sanitizer must be in the Java process before the library is loaded. A
    // finding of a sanitizer ends the test process; Java's own use of signals and its memory
    // are not theirs to judge.
    doFirst { environment("LD_PRELOAD", File(hostDir, "asan_runtime.txt").readText().trim()) }
    environment("ASAN_OPTIONS", "handle_segv=0:detect_leaks=0")
    environment("UBSAN_OPTIONS", "print_stacktrace=1")
    // Java checks every JNI call. What it only warns of ("WARNING in native method") is an
    // error here: the warning comes from the test process itself, not through a test.
    jvmArgs("-Xcheck:jni")
    val jniWarnings = mutableListOf<String>()
    val watch = StandardOutputListener { text ->
        if ("WARNING" in text && "native method" in text) jniWarnings += text.toString().trim()
    }
    logging.addStandardOutputListener(watch)
    logging.addStandardErrorListener(watch)
    doLast {
        if (jniWarnings.isNotEmpty()) throw GradleException("JNI warnings:\n" + jniWarnings.joinToString("\n"))
    }
}

dependencies {
    // tests on the PC only (app/src/test), not in the APK: org.json is Android's, the
    // android.jar of unit tests has only stubs of it
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
