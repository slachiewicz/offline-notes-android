plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

/*
 * CPU target for the native code, chosen at build time:
 *   default:            ARMv8.6 with i8mm and bf16 (Snapdragon 8 Gen 1 and newer, 2022+): fastest
 *   -PcpuArch=portable: ARMv8.2 with dotprod and fp16, for phones from about 2018 on
 * The app refuses to load the library on a phone without the features, instead of SIGILL.
 */
val cpuTargets = mapOf(
    "modern" to ("armv8.6-a+dotprod+i8mm+bf16+fp16" to "asimddp,i8mm,bf16,fphp"),
    "portable" to ("armv8.2-a+dotprod+fp16" to "asimddp,fphp"),
)
val cpuTarget = (findProperty("cpuArch") as String?) ?: "modern"
val (cpuArch, cpuFeatures) = cpuTargets[cpuTarget] ?: error("cpuArch must be one of ${cpuTargets.keys}")

android {
    namespace = "dev.offlinenotes"
    compileSdk {
        // Compose 1.13 requires android-37.1 or later.
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "dev.offlinenotes"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "CPU_FEATURES", "\"$cpuFeatures\"")
        buildConfigField("String", "CPU_TARGET", "\"$cpuTarget\"")

        ndk {
            // Phones only; the models are too heavy for 32-bit devices.
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DCMAKE_BUILD_TYPE=Release", "-DANDROID_STL=c++_shared", "-DOFFLINENOTES_CPU_ARCH=$cpuArch")
                cppFlags += "-std=c++17"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        debug {
            // Native code is unusably slow without optimisation, even in debug builds.
            externalNativeBuild { cmake { arguments += "-DCMAKE_BUILD_TYPE=Release" } }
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

    packaging {
        // sherpa-onnx's C and C++ APIs; the app uses only its JNI library.
        jniLibs.excludes += listOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.all { it.useJUnitPlatform() }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // Parakeet runs on sherpa-onnx; Whisper and the LLMs stay on ggml (src/main/cpp).
    implementation("com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v2.0.3@aar")

    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    // Android's org.json is a stub in unit tests; tinyasr's results are JSON.
    testImplementation("org.json:json:20261213")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
