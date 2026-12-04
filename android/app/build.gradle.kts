plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseKeystoreFile = file(System.getenv("ANDROID_KEYSTORE_PATH") ?: "../keystore.jks")
val hasReleaseSigning = releaseKeystoreFile.exists() &&
    !System.getenv("ANDROID_KEYSTORE_PASS").isNullOrBlank() &&
    !System.getenv("ANDROID_KEY_ALIAS").isNullOrBlank() &&
    !System.getenv("ANDROID_KEY_PASS").isNullOrBlank()

android {
    namespace = "com.bridgemeet.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.bridgemeet.app"
        minSdk = 26
        targetSdk = 35
        versionCode = (System.getenv("BRIDGEMEET_APK_VERSION_CODE")?.toIntOrNull()) ?: 1
        versionName = System.getenv("BRIDGEMEET_APK_VERSION_NAME") ?: "3.1.0"

        buildConfigField(
            "String",
            "OTA_MANIFEST_URL",
            "\"https://stvvyj.github.io/bridgemeet/ota-manifest.json\""
        )
        buildConfigField(
            "String",
            "BASE_WEB_ORIGIN",
            "\"https://stvvyj.github.io/bridgemeet/\""
        )
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = System.getenv("ANDROID_KEYSTORE_PASS")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASS")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.12.1")
}
