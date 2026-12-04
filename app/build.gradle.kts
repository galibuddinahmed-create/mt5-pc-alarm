plugins {
    id("com.android.application")
}

// GitHub Actions supplies the run number (so every build can update the previous one), the signing
// key and the private PC link (relay topic + encryption key, the same values as the PC's link.txt).
// Local builds without these produce an unsigned APK that isn't linked to a PC.
val ciRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
val signingStoreFile: String? = System.getenv("SIGNING_STORE_FILE")?.takeIf { it.isNotBlank() }
val linkTopic: String = System.getenv("LINK_TOPIC")?.trim().orEmpty()
// Only the emulator test overrides the relay (with its fake one).
val linkRelay: String = System.getenv("LINK_RELAY")?.trim().orEmpty().ifEmpty { "https://ntfy.sh/" }
val linkKey: String = System.getenv("LINK_KEY")?.trim().orEmpty()
// The Firebase backup route: this app's settings in the owner's Firebase project "mt5-pc-alarm" (GitHub
// secrets FCM_*). Without them the app works without that backup.
fun env(name: String): String = System.getenv(name)?.trim().orEmpty()

android {
    namespace = "com.gahmed.mt5pcalarm"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.gahmed.mt5pcalarm"
        minSdk = 26
        targetSdk = 37
        versionCode = ciRunNumber
        versionName = "1.0.$ciRunNumber"
        buildConfigField("String", "LINK_TOPIC", "\"$linkTopic\"")
        buildConfigField("String", "LINK_RELAY", "\"$linkRelay\"")
        buildConfigField("String", "LINK_KEY", "\"$linkKey\"")
        buildConfigField("String", "FCM_PROJECT_ID", "\"${env("FCM_PROJECT_ID")}\"")
        buildConfigField("String", "FCM_APP_ID", "\"${env("FCM_APP_ID")}\"")
        buildConfigField("String", "FCM_API_KEY", "\"${env("FCM_API_KEY")}\"")
        buildConfigField("String", "FCM_SENDER_ID", "\"${env("FCM_SENDER_ID")}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            if (signingStoreFile != null) {
                storeFile = file(signingStoreFile)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
                storeType = "pkcs12"
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = if (signingStoreFile != null) signingConfigs.getByName("release") else null
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    // Firebase Cloud Messaging, the backup route (and its delivery before the first unlock after a restart).
    implementation(platform("com.google.firebase:firebase-bom:35.2.0"))
    implementation("com.google.firebase:firebase-messaging")
    implementation("com.google.firebase:firebase-messaging-directboot")
    testImplementation("junit:junit:4.13.2")
    // The real org.json for unit tests (Android's own copy only exists on a phone).
    testImplementation("org.json:json:20250517")
}
