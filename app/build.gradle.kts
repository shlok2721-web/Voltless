plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.voltless.companion"
    compileSdk = 35

    defaultConfig {
        // Kept under moe.shizuku.privileged.api.* with "voltless" in it. Shizuku clients do not detect the
        // server by package name (they wait for the binder it pushes into their own provider), so this
        // is only for tools that like to see a Shizuku-looking id. Change freely.
        applicationId = "moe.shizuku.privileged.api.voltless"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        // Only ship English strings; AppCompat/Material/Compose translations are dead weight here.
        // (AGP 8.7 API; `androidResources.localeFilters` only exists from AGP 8.8.)
        resourceConfigurations += "en"
        // Conscrypt and spake2 ship native libs per ABI; arm64 covers every minSdk 29+ phone in
        // practice and cuts the APK a lot. Add "armeabi-v7a" here if you must support 32-bit devices.
        ndk { abiFilters += "arm64-v8a" }
    }

    // Don't embed Play-only dependency metadata blobs in the APK.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true // moe.shizuku.server.* (Shizuku's own wire contract) lives in app/src/main/aidl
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
                "META-INF/LGPL2.1",
                "META-INF/*.kotlin_module",
                "META-INF/proguard/**",
                "META-INF/maven/**",
                "META-INF/services/javax.*",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                "kotlin/**",
                "**/*.kotlin_builtins",
                "**/*.kotlin_metadata"
            )
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    // Required for adb pairing: libadb loads org.conscrypt.OpenSSLProvider by reflection to get TLS 1.3
    // with exportKeyingMaterial, which the platform Conscrypt does not expose to apps.
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    // Used only to mint the self-signed client certificate for the adb TLS handshake.
    implementation("org.bouncycastle:bcpkix-jdk18on:1.81")
}

// libadb-android pulls in the old bcprov-jdk15on (1.69) transitively, which clashes with the
// bcprov-jdk18on that bcpkix-jdk18on needs (same package names -> duplicate classes). Keep only
// the jdk18on family; it is API-compatible with what libadb-android expects.
configurations.all {
    exclude(group = "org.bouncycastle", module = "bcprov-jdk15on")
    exclude(group = "org.bouncycastle", module = "bcprov-jdk15to18")
    exclude(group = "org.bouncycastle", module = "bcpkix-jdk15on")
    exclude(group = "org.bouncycastle", module = "bcutil-jdk15on")
}
