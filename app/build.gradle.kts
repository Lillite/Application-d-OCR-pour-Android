import java.net.URI
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.omniocr"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.omniocr"
        minSdk = 28
        targetSdk = 36
        versionCode = 3
        versionName = "1.1.1"
        // OnePlus 15 (Snapdragon 8 Elite Gen 5) = arm64-v8a only → much smaller APK.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    signingConfigs {
        // Stable key from the CI secrets (same signature on every build → updates install over the
        // previous version). Without it, the runner's random debug key is used.
        val ks = System.getenv("OMNIOCR_KEYSTORE_FILE")
        if (!ks.isNullOrBlank() && file(ks).exists()) create("stable") {
            storeFile = file(ks)
            storePassword = System.getenv("OMNIOCR_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("OMNIOCR_KEY_ALIAS") ?: "omniocr"
            keyPassword = System.getenv("OMNIOCR_KEYSTORE_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("stable") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { compose = true; buildConfig = true }
    lint { checkReleaseBuilds = false; abortOnError = false }

    androidResources { noCompress += listOf("onnx", "traineddata") }

    packaging {
        jniLibs {
            useLegacyPackaging = false
            // bytedeco ships the ffmpeg/ffprobe command-line programs in lib/<abi>/: they are not
            // libraries, get compressed, and make the installer reject the APK. Not needed.
            excludes += listOf("lib/*/ffmpeg", "lib/*/ffprobe")
        }
        resources {
            excludes += listOf(
                "META-INF/{AL2.0,LGPL2.1}", "META-INF/DEPENDENCIES", "META-INF/LICENSE*",
                "META-INF/NOTICE*", "META-INF/INDEX.LIST", "META-INF/*.kotlin_module",
                "META-INF/versions/9/previous-compilation-data.bin", "META-INF/native-image/**",
                // bytedeco's ffmpeg/ffprobe programs (see jniLibs above), also packaged as Java resources
                "lib/*/ffmpeg", "lib/*/ffprobe",
            )
        }
    }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    // Compose / AndroidX
    val composeBom = platform("androidx.compose:compose-bom:2025.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.navigation:navigation-compose:2.9.6")
    implementation("androidx.datastore:datastore-preferences:1.1.7")
    implementation("androidx.exifinterface:exifinterface:1.4.1")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Camera
    val camerax = "1.5.2"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("androidx.camera:camera-mlkit-vision:$camerax")

    // Google ML Kit (bundled, 100% offline)
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
    implementation("com.google.mlkit:text-recognition-devanagari:16.0.1")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    implementation("com.google.mlkit:language-id:17.0.6")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0")

    // PaddleOCR PP-OCRv5 through ONNX Runtime
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.23.2")
    // Tesseract 5 (100+ languages) with OpenMP
    implementation("cz.adaptech.tesseract4android:tesseract4android-openmp:4.9.0")
    // OpenCV for image pre-processing / geometry
    implementation("org.opencv:opencv:4.12.0")
    // FFmpeg (video decoding of every format: old AVI DivX/Xvid, 10-bit MKV, WMV…), arm64 only
    val ffmpeg = "8.1.2-1.5.14"
    implementation("org.bytedeco:ffmpeg:$ffmpeg")
    implementation("org.bytedeco:ffmpeg:$ffmpeg:android-arm64")
    implementation("org.bytedeco:javacpp:1.5.14")
    implementation("org.bytedeco:javacpp:1.5.14:android-arm64")

    // Claude Vision (optional, cloud)
    implementation("com.anthropic:anthropic-java:3.3.0")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("io.coil-kt.coil3:coil-compose:3.3.0")
}

// ---------------------------------------------------------------------------------------------
// Bundled PP-OCRv5 models (downloaded once at build time, from the RapidOCR model zoo).
// ---------------------------------------------------------------------------------------------
val bundledModels = mapOf(
    "det_mobile.onnx" to "det/ch_PP-OCRv5_det_mobile.onnx",
    "cls_mobile.onnx" to "cls/ch_PP-LCNet_x0_25_textline_ori_cls_mobile.onnx",
    "rec_latin.onnx" to "rec/latin_PP-OCRv5_rec_mobile.onnx",
    "rec_ch.onnx" to "rec/ch_PP-OCRv5_rec_mobile.onnx",
)
val downloadModels by tasks.registering {
    val outDir = layout.projectDirectory.dir("src/main/assets/models")
    outputs.dir(outDir)
    doLast {
        val base = "https://www.modelscope.cn/models/RapidAI/RapidOCR/resolve/master/onnx/PP-OCRv5/"
        bundledModels.forEach { (name, path) ->
            val f = outDir.file(name).asFile
            if (!f.exists() || f.length() < 100_000) {
                f.parentFile.mkdirs()
                logger.lifecycle("Downloading $name")
                URI(base + path).toURL().openStream().use { input -> f.outputStream().use { input.copyTo(it) } }
            }
        }
    }
}
tasks.named("preBuild") { dependsOn(downloadModels) }
