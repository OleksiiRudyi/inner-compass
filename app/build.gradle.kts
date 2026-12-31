plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.example.gnssguard"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.gnssguard"
        minSdk = 29
        targetSdk = 35
        versionCode = 24
        versionName = "0.9.4"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Same key as the debug builds, so a release installs over them and keeps the app's data.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        noCompress += "bin" // the road map is compressed already
    }

    lint {
        // Concerns FragmentActivity only. MainActivity is a ComponentActivity; the old Fragment library
        // comes with play-services-location and the app does not use it.
        disable += "InvalidFragmentVersionForActivityResult"
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    // Mock mode of Google's location service: Maps follows the app while the phone's GPS stays real.
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    // Compose BOM
    implementation(platform("androidx.compose:compose-bom:2025.01.01"))

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
}
