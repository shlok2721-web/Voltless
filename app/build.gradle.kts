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
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            // BouncyCastle jars (bcprov/bcpkix/bcutil) each ship the same META-INF metadata files.
            excludes += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/versions/**/OSGI-INF/MANIFEST.MF",
                "META-INF/MANIFEST.MF",
                "META-INF/*.version",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1"
            )
        }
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
    // Used only to mint the self-signed client certificate for the adb TLS handshake.
    implementation("org.bouncycastle:bcpkix-jdk18on:1.78.1")
}

// libadb-android pulls in the old bcprov-jdk15on (1.69) transitively, which clashes with the
// bcprov-jdk18on that bcpkix-jdk18on needs (same package names -> duplicate classes). Keep only
// the jdk18on family; it is API-compatible with what libadb-android expects.
configurations.all {
    exclude(group = "org.bouncycastle", module = "bcprov-jdk15on")
    exclude(group = "org.bouncycastle", module = "bcpkix-jdk15on")
    exclude(group = "org.bouncycastle", module = "bcutil-jdk15on")
}
