plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val buildNumber = (System.getenv("BUILD_NUMBER") ?: "1").toInt()
// wersja: adasVersion (gradle.properties); beta: "0.1-betaN", N = numer builda - betaBase
val adasVersion = (project.findProperty("adasVersion") as String?) ?: "0.1"
val adasBeta = (project.findProperty("adasBeta") as String?) == "true"
val betaBase = (project.findProperty("betaBase") as String?)?.toIntOrNull() ?: 0

android {
    namespace = "pl.mati.caros.adas"
    compileSdk = 34

    defaultConfig {
        applicationId = "pl.mati.caros.adas"
        minSdk = 24
        targetSdk = 34
        versionCode = buildNumber
        versionName = if (adasBeta) "$adasVersion-beta${buildNumber - betaBase}" else adasVersion
        buildConfigField("String", "UPDATE_REPO", "\"matixpompayt/Caros-adas\"")
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    signingConfigs {
        create("adas") {
            // stały klucz – aktualizacje instalują się na starą wersję
            storeFile = rootProject.file("keystore/adas.jks")
            storePassword = "caros-2026"
            keyAlias = "adas"
            keyPassword = "caros-2026"
        }
    }

    buildTypes {
        debug { signingConfig = signingConfigs.getByName("adas") }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("adas")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures { buildConfig = true }

    // model musi być nieskompresowany, żeby dało się go zmapować w pamięci
    androidResources { noCompress += "tflite" }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            pickFirsts += listOf("lib/*/libc++_shared.so", "lib/*/libjpeg-turbo1500.so", "lib/*/libusb100.so", "lib/*/libuvc.so")
        }
        resources { excludes += listOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/*.kotlin_module") }
    }

    lint { abortOnError = false; checkReleaseBuilds = false }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    // kamera USB (UVC) – Maven Central
    implementation("com.herohan:UVCAndroid:1.0.13")
    // kamera telefonu
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.lifecycle:lifecycle-service:2.6.2")
    implementation("androidx.camera:camera-view:1.3.4")
    implementation("androidx.camera:camera-video:1.3.4")
    // OCR liczb na znakach (na urządzeniu, model w APK)
    implementation("com.google.mlkit:text-recognition:16.0.1")
    // TensorFlow Lite – detekcja aut / pieszych
    implementation("org.tensorflow:tensorflow-lite:2.14.0")
    implementation("org.tensorflow:tensorflow-lite-gpu:2.14.0")
    implementation("org.tensorflow:tensorflow-lite-gpu-api:2.14.0")
}
