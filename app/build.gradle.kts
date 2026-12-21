plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

// Fester Signaturschlüssel aus GitHub-Secrets (siehe README). Nur mit immer demselben Schlüssel
// kann Android eine installierte App aktualisieren, statt sie neu installieren zu müssen.
val signingKeystore: String? = System.getenv("SIGNING_KEYSTORE_FILE")

// Versionscode steigt mit jedem GitHub-Build automatisch.
// Versionsname: Release-Builds genau die Version (RELEASE_VERSION aus dem Workflow oder der Release-Tag),
// alle anderen Builds version.txt plus Build-Nummer, z. B. 2.22.3-build512.
val runNumber: Int? = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
val baseVersion: String = rootProject.file("version.txt").readText().trim()
val tagName: String? = System.getenv("GITHUB_REF_NAME")
    ?.takeIf { System.getenv("GITHUB_REF")?.startsWith("refs/tags/") == true }
    ?.takeIf { it.matches(Regex("[vV]?\\d+(\\.\\d+)*")) }
val releaseVersion: String? = System.getenv("RELEASE_VERSION")?.takeIf { it.isNotBlank() }
    ?: tagName?.trimStart('v', 'V')

android {
    namespace = "de.funkstrecke"
    compileSdk = 35

    defaultConfig {
        applicationId = "de.funkstrecke"
        minSdk = 26
        targetSdk = 35
        versionCode = if (runNumber != null) 100 + runNumber else 4
        versionName = releaseVersion ?: if (runNumber != null) "$baseVersion-build$runNumber" else baseVersion
    }

    signingConfigs {
        if (signingKeystore != null) {
            create("funkstrecke") {
                storeFile = file(signingKeystore)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            if (signingKeystore != null) signingConfig = signingConfigs.getByName("funkstrecke")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Ohne Schlüssel (z. B. in einem Fork) mit dem Debug-Schlüssel, damit die APK installierbar bleibt.
            signingConfig = signingConfigs.getByName(if (signingKeystore != null) "funkstrecke" else "debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    // Tests der reinen Logik laufen ohne Gerät; Android-Aufrufe liefern dort Standardwerte.
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.5")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Room 2.7+ unterstützt KSP2; room-ktx ist seit 2.7 in room-runtime enthalten.
    implementation("androidx.room:room-runtime:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.osmdroid:osmdroid-android:6.1.20")
    // Geofencing für die Heimatbasis
    implementation("com.google.android.gms:play-services-location:21.3.0")

    testImplementation("junit:junit:4.13.2")
    // Datenbank-Tests (Sicherung, Migration) auf dem Rechner statt auf einem Gerät
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
