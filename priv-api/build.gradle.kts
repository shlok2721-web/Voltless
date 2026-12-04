plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// Small standalone library other apps depend on to talk to Voltless's privileged server, without
// needing any of Voltless's own app code — just this module's AIDL-generated client stub plus
// PrivApi.kt's one call() to Voltless's ContentProvider.
android {
    namespace = "com.voltless.priv.api"
    compileSdk = 35

    defaultConfig {
        minSdk = 24 // a caller app isn't bound by Voltless's own minSdk 29
    }

    buildFeatures {
        aidl = true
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
    implementation("androidx.core:core-ktx:1.15.0")
}
