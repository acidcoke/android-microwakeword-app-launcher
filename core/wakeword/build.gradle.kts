plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "io.github.acidcoke.wwlauncher.wakeword"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    ndkVersion = "30.0.16248370"

    defaultConfig {
        minSdk = 26
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
            }
        }
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

// JVM unit tests run the real native engine: build it for the host with the system CMake
// (the same CMakeLists.txt as the Android build) and point the tests at the library.
val hostNativeDir = layout.buildDirectory.dir("hostNative")
val buildHostNative by tasks.registering(Exec::class) {
    val src = file("src/main/cpp")
    val out = hostNativeDir.get().asFile
    inputs.dir(src)
    inputs.dir(rootProject.file("third_party"))
    outputs.dir(out)
    commandLine(
        "sh", "-c",
        "cmake -S '$src' -B '$out' -DCMAKE_BUILD_TYPE=Release -DMWW_HOST_TOOLS=ON >/dev/null && " +
            "cmake --build '$out' -j 4 --target microwakeword mww_cli",
    )
}

tasks.withType<Test>().configureEach {
    dependsOn(buildHostNative)
    systemProperty("mww.nativeLib", hostNativeDir.get().file("libmicrowakeword.so").asFile.absolutePath)
    systemProperty("mww.models", rootProject.file("app/src/main/assets/wakeword").absolutePath)
    maxHeapSize = "1g"
}
