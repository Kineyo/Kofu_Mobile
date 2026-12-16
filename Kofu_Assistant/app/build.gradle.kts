import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    // Mantener namespace = "com.kofu.assistant" para preservar firmas JNI en libkofu_engine.so
    namespace = "com.kofu.assistant"
    compileSdk = 35
    ndkVersion = "26.1.10909125"

    defaultConfig {
        // Coexistencia side-by-side con Kofu Mobile (com.kofu.assistant)
        applicationId = "com.kofu.nori"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "3.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    flavorDimensions += "silicon"
    productFlavors {
        create("node7nm") {
            dimension = "silicon"
            minSdk = 21
            targetSdk = 35
            versionNameSuffix = "-7nm"
            buildConfigField("String", "SILICON_TIER", "\"7NM_LEGACY\"")
            buildConfigField("boolean", "LITERT_ENABLED", "false")
            externalNativeBuild {
                cmake {
                    arguments += listOf(
                        "-DKOFU_SILICON_TIER=7NM",
                        "-DKOFU_ARM_ARCH=armv8-a"
                    )
                }
            }
        }
        create("node5nm") {
            dimension = "silicon"
            minSdk = 26
            targetSdk = 35
            versionNameSuffix = "-5nm"
            buildConfigField("String", "SILICON_TIER", "\"5NM_MAINSTREAM\"")
            buildConfigField("boolean", "LITERT_ENABLED", "true")
            externalNativeBuild {
                cmake {
                    arguments += listOf(
                        "-DKOFU_SILICON_TIER=5NM",
                        "-DKOFU_ARM_ARCH=armv8.2-a+dotprod+fp16"
                    )
                }
            }
        }
        create("frontierSub5nm") {
            dimension = "silicon"
            minSdk = 34
            targetSdk = 35
            versionNameSuffix = "-frontier"
            buildConfigField("String", "SILICON_TIER", "\"FRONTIER_SUB5NM\"")
            buildConfigField("boolean", "LITERT_ENABLED", "true")
            externalNativeBuild {
                cmake {
                    arguments += listOf(
                        "-DKOFU_SILICON_TIER=FRONTIER",
                        "-DKOFU_ARM_ARCH=armv8.6-a+dotprod+fp16+i8mm"
                    )
                }
            }
        }
    }

    sourceSets {
        getByName("node5nm") {
            java.srcDirs("src/litert/java")
        }
        getByName("frontierSub5nm") {
            java.srcDirs("src/litert/java")
        }
    }

    signingConfigs {
        create("release") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    androidResources {
        // Evita que AAPT2 comprima pesos de modelos y bancos KBIN para mmap / lectura directa
        noCompress += listOf("litertlm", "tflite", "task", "gguf", "bin", "kbin")
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // AndroidX Core & Lifecycle
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.10.1")

    // Coroutines (alineado con litertlm-android:0.20.1)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    // Jetpack Compose BOM & UI
    implementation(platform("androidx.compose:compose-bom:2025.02.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.animation:animation")

    // Google LiteRT-LM (GPU Adreno / NPU) — aislado en flavors con minSdk >= 24
    // El flavor node7nm (minSdk = 21) usa el stub en src/node7nm/java
    "node5nmImplementation"("com.google.ai.edge.litertlm:litertlm-android:0.20.1")
    "frontierSub5nmImplementation"("com.google.ai.edge.litertlm:litertlm-android:0.20.1")

    // Descarga de modelos desde HuggingFace / GitHub Releases
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Carga de Imágenes Asíncrona en Compose
    implementation("io.coil-kt:coil-compose:2.6.0")

    // Testing & Debug Tooling
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
