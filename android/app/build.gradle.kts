import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Signing: CI/Play builds can pass their own key through environment variables;
// otherwise the shared sideload key in android/keystore is used, so every build
// (local or GitHub Actions) has the same signature and installs as an update.
val ksFile = System.getenv("SCANPRESS_KEYSTORE")?.let { file(it) } ?: rootProject.file("keystore/scanpress-sideload.jks")
val ksPass = System.getenv("SCANPRESS_KEYSTORE_PASSWORD") ?: "scanpress"
val ksAlias = System.getenv("SCANPRESS_KEY_ALIAS") ?: "scanpress"
val ksKeyPass = System.getenv("SCANPRESS_KEY_PASSWORD") ?: ksPass

android {
    namespace = "com.pdftreasury.scanpress"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.pdftreasury.scanpress"
        minSdk = 26
        targetSdk = 35
        versionCode = (System.getenv("VERSION_CODE") ?: "1").toInt()
        versionName = "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // One APK per CPU type (arm64 = nearly every phone) plus a universal APK.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }

    signingConfigs {
        create("shared") {
            storeFile = ksFile
            storePassword = ksPass
            keyAlias = ksAlias
            keyPassword = ksKeyPass
        }
    }

    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("shared") }
        getByName("release") {
            isMinifyEnabled = false          // OpenCV + ML Kit use JNI/reflection
            signingConfig = signingConfigs.getByName("shared")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

    buildFeatures { viewBinding = true }

    packaging {
        jniLibs {
            useLegacyPackaging = false               // keep .so uncompressed + 16 KB aligned
            excludes += "lib/x86/**"                 // 32-bit x86: no phones, saves ~40 MB
        }
    }

    lint {
        abortOnError = true
        textReport = true
        textOutput = file("stdout")
        checkReleaseBuilds = true
        disable += listOf("HardcodedText", "SetTextI18n", "GradleDependency", "NewerVersionAvailable",
            "AndroidGradlePluginVersion", "OldTargetApi", "MonochromeLauncherIcon", "ObsoleteSdkInt")
    }
}

dependencies {
    implementation(project(":core"))
    implementation("org.opencv:opencv:4.12.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-devanagari:16.0.1")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:language-id:17.0.6")
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("androidx.security:security-crypto:1.1.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.google.android.material:material:1.13.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.exifinterface:exifinterface:1.4.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")

    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
