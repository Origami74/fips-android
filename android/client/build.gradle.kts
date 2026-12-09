plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// The client side of a shared FIPS node: the AIDL interface and a small
// Kotlin wrapper that binds it. No native code: the app that uses it runs
// fips-host's share::Client on the pipe it gets.
android {
    namespace = "org.fips.client"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")
    }

    buildFeatures { aidl = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
