import java.util.Properties

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing comes from environment variables set by CI (GitHub
// secrets). Without them, release builds fall back to the debug key so
// forks and local builds still work.
val keystoreFile = System.getenv("TARTARUS_KEYSTORE_FILE")
val hasReleaseKey = !keystoreFile.isNullOrBlank() && file(keystoreFile).exists()

val versionProps = Properties().apply {
    rootProject.file("version.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "io.github.itzaeksia.tartarus"
    // GeckoView 162 needs Android 17 QPR2 APIs (37.2) at compile time.
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "io.github.itzaeksia.tartarus"
        minSdk = 26
        targetSdk = 36
        versionCode = (versionProps.getProperty("versionCode") ?: "1").toInt()
        versionName = versionProps.getProperty("versionName") ?: "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = file(keystoreFile!!)
                storePassword = System.getenv("TARTARUS_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("TARTARUS_KEY_ALIAS")
                keyPassword = System.getenv("TARTARUS_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // GeckoView is most of the APK and can't be shrunk much, so R8
            // isn't worth the risk of stripping something it loads by reflection.
            isMinifyEnabled = false
            signingConfig = if (hasReleaseKey) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = false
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
    lint {
        // Lint runs in CI review, not as a release gate for alpha builds.
        checkReleaseBuilds = false
        abortOnError = false
    }
    packaging {
        // Compress native libraries in the APK. GeckoView's engine is huge
        // uncompressed; this roughly halves the download.
        jniLibs.useLegacyPackaging = true
    }
    androidResources {
        // The filter bundle is already dense; compressing it gains nothing.
        noCompress += "bundle"
        // The default pattern drops folders starting with "_", which removes
        // uBlock Origin's _locales folder and stops it loading.
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:!CVS:!thumbs.db:!picasa.ini:!*~"
    }
    dependenciesInfo {
        // F-Droid rejects the encrypted dependency blob Google adds by default.
        includeInApk = false
        includeInBundle = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.06.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.1")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("org.mozilla.geckoview:geckoview:162.0.20261204170453")

    testImplementation("junit:junit:4.13.2")

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
