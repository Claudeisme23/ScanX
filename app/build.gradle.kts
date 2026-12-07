plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.scanx.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.scanx.app"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        // English and French are the app's languages; drop the other locales libraries bring in.
        resourceConfigurations += listOf("en", "fr")
        // Phones run ARM; the x86 libraries that dependencies ship are only for emulators.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    // Release signing reads the keystore from environment variables set by the CI workflow
    // (from GitHub Actions secrets), so no key or password is ever committed.
    val keystorePath = System.getenv("SCANX_KEYSTORE_PATH")
    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storeType = "pkcs12"
                storePassword = System.getenv("SCANX_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("SCANX_KEY_ALIAS")
                keyPassword = System.getenv("SCANX_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            // R8 drops unused code and resources; keep rules for reflective libraries are in proguard-rules.pro.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Without the release key (no CI secrets yet) the optimized build is signed with the
            // debug key, so it installs exactly like the debug APK does.
            signingConfig = if (keystorePath != null) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging {
        resources {
            excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/*.kotlin_module")
            // Post-quantum tables from BouncyCastle; PDF passwords use AES, which doesn't read these.
            excludes += setOf("org/bouncycastle/pqc/**")
        }
        // Store the translator's native library compressed: a much smaller download, unpacked once at install.
        jniLibs { useLegacyPackaging = true }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0-beta1")
    // OCR and language detection use the same ML Kit models, delivered and updated by
    // Google Play services instead of being packed into the APK (the app already relies
    // on Play services for the document scanner). This keeps the APK tens of MB lighter.
    implementation("com.google.android.gms:play-services-mlkit-text-recognition:19.0.1")
    implementation("com.google.android.gms:play-services-mlkit-text-recognition-chinese:16.0.1")
    implementation("com.google.android.gms:play-services-mlkit-language-id:17.0.0")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
}
