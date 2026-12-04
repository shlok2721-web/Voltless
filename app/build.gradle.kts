plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.voltless.companion"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.voltless.companion"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with the auto-generated debug keystore so the CI APK installs directly.
            // Replace with your own keystore before distributing beyond your own devices.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation(project(":priv-api"))

    // Wireless-debugging (adb) client used by com.voltless.priv.starter to pair with and connect
    // to the device's own Developer options > Wireless debugging over mDNS. Published via
    // JitPack (see settings.gradle.kts), confirmed against the library's own README/issue
    // tracker as of writing — but check github.com/MuntashirAkon/libadb-android for a newer tag
    // before building, since this was pinned without being able to browse its releases page.
    implementation("com.github.MuntashirAkon:libadb-android:1.0.1")
    // Portable (non-hidden-API) sun.security.x509 classes, used only to mint the self-signed
    // client certificate VoltlessAdbConnectionManager presents during the adb TLS handshake.
    implementation("com.github.MuntashirAkon:sun-security-android:1.1")
}
