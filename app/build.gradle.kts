plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "de.meepire.leapwoofer"
    compileSdk = 35

    defaultConfig {
        applicationId = "de.meepire.leapwoofer"
        // Android 7.0. The Oreo-only calls (startForegroundService, notification channels)
        // go through ContextCompat or an SDK_INT guard.
        minSdk = 24
        targetSdk = 30
        // xx·100000000 + yymmdd·100 + zz
        versionCode = 27010201
        versionName = "00.270102.01"

    }

    signingConfigs {
        create("release") {
            // Secrets come from the environment (CI) or from the local keystore folder.
            val store = System.getenv("SIGNING_KEYSTORE_PATH") ?: rootProject.file("release.jks").absolutePath
            storeFile = file(store)
            storePassword = System.getenv("SIGNING_STORE_PASSWORD") ?: rootProject.file("keystore-credentials.txt")
                .takeIf { it.exists() }?.readLines()?.firstOrNull { it.startsWith("STORE_PW=") }?.substringAfter("=")
            keyAlias = System.getenv("SIGNING_KEY_ALIAS") ?: "leapwoofer"
            keyPassword = System.getenv("SIGNING_KEY_PASSWORD") ?: rootProject.file("keystore-credentials.txt")
                .takeIf { it.exists() }?.readLines()?.firstOrNull { it.startsWith("KEY_PW=") }?.substringAfter("=")
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    lint {
        // targetSdk 30 is intentional for the Android 11 target device.
        abortOnError = false
        checkReleaseBuilds = false
    }
    testOptions {
        // The hardware maths is pure, but it reads android.* constants — keep stubbed
        // framework calls returning defaults instead of throwing.
        unitTests.isReturnDefaultValues = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
}

dependencies {

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    testImplementation("junit:junit:4.13.2")


}