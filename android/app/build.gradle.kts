plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing: the keystore file and both passwords stay outside the repository.
// Passwords come from the environment (WG_STORE_PASS / WG_KEY_PASS) or from a Gradle property of the
// same name in ~/.gradle/gradle.properties. Never write them in this file.
val releaseKeystore = file("whisperglass-release.jks")
fun signingSecret(name: String): String? =
    (System.getenv(name) ?: providers.gradleProperty(name).orNull)?.takeIf { it.isNotBlank() }
val releaseStorePass = signingSecret("WG_STORE_PASS")
val releaseKeyPass = signingSecret("WG_KEY_PASS")
val canSignRelease = releaseKeystore.exists() && releaseStorePass != null && releaseKeyPass != null

// A keystore without passwords must stop a release build. A silent fall back to the debug key would
// produce an APK that cannot update an installed release.
gradle.taskGraph.whenReady {
    val buildsRelease = allTasks.any { task ->
        task.project == project && task.name.endsWith("Release") &&
            (task.name.startsWith("assemble") || task.name.startsWith("package") || task.name.startsWith("bundle"))
    }
    if (buildsRelease && releaseKeystore.exists() && !canSignRelease) {
        throw GradleException(
            "whisperglass-release.jks is present but WG_STORE_PASS / WG_KEY_PASS are not set. " +
                "Set them as environment variables or in ~/.gradle/gradle.properties."
        )
    }
}

android {
    namespace = "com.whisperglass.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.whisperglass.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 24
        versionName = "2.8.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        create("release") {
            if (canSignRelease) {
                storeFile = releaseKeystore
                storePassword = releaseStorePass
                keyAlias = "whisperglass"
                keyPassword = releaseKeyPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (canSignRelease) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
            // For the emulator test in CI. The release APK keeps the two ARM types only.
            ndk { abiFilters += "x86_64" }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    androidResources {
        noCompress += "onnx"
    }

    testOptions {
        unitTests.all { test ->
            // The replay harness prints its report; show it (and full failures) in the build log.
            test.testLogging {
                showStandardStreams = true
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
            test.maxHeapSize = "1g"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")

    // On-device Neural VAD (Silero) + Neural Speaker Verification (WeSpeaker CAM++ INT8)
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")

    // CameraX for optional POV gaze detection
    val cameraxVersion = "1.3.4"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")

    // OkHttp for resilient low-latency Gemini Live WebSocket
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    testImplementation("junit:junit:4.13.2")
    // Replay harness: desktop ONNX Runtime natives (same version as the Android runtime above) and a real
    // org.json, so the JVM unit tests can run the bundled models and the speaker profile code off-device.
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.22.0")
    testImplementation("org.json:json:20240303")

    // Emulator test: opens the real app against a small server on the test phone that acts like Gemini.
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
