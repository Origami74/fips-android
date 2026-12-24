import java.util.Properties
import org.gradle.api.tasks.Exec

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// ---------------------------------------------------------------------------
// Rust cross-compile: cargo-ndk builds ../../rust (libfips_android.so) into
// jniLibs, which Gradle packages. arm64-v8a by default; more with
// -Pfips.abis=arm64-v8a,armeabi-v7a (or FIPS_ABIS).
// ---------------------------------------------------------------------------
val rustDir = layout.projectDirectory.dir("../../rust")
val rustOutputDir = layout.projectDirectory.dir("src/main/jniLibs")

val fipsAbis: List<String> =
    ((findProperty("fips.abis") as String?) ?: System.getenv("FIPS_ABIS") ?: "arm64-v8a")
        .split(',').map { it.trim() }.filter { it.isNotEmpty() }

tasks.register<Exec>("buildRust") {
    workingDir = rustDir.asFile
    commandLine(
        *(listOf("cargo", "ndk")
            + fipsAbis.flatMap { listOf("--target", it) }
            + listOf(
                "--platform", "29",
                "--output-dir", rustOutputDir.asFile.absolutePath,
                "build", "--release",
            )).toTypedArray()
    )
}

tasks.matching { it.name in listOf("mergeDebugNativeLibs", "mergeReleaseNativeLibs") }
    .configureEach { dependsOn("buildRust") }

// ---------------------------------------------------------------------------
// Release signing: android/keystore.properties (gitignored) with storeFile,
// storePassword, keyAlias and keyPassword, or the FIPS_RELEASE_* environment
// variables the Release workflow sets. With neither, release builds are
// unsigned.
// ---------------------------------------------------------------------------
val keystoreProps = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}

fun signingProp(key: String, env: String): String? =
    keystoreProps.getProperty(key) ?: System.getenv(env)

val releaseStoreFile: String? = signingProp("storeFile", "FIPS_RELEASE_STORE_FILE")

android {
    namespace = "org.fips.node"
    compileSdk = 36

    defaultConfig {
        applicationId = "org.fips.node"
        minSdk = 29
        targetSdk = 36
        // The Release workflow sets both, from the tag.
        versionCode = System.getenv("FIPS_VERSION_CODE")?.toIntOrNull() ?: 1
        versionName = System.getenv("FIPS_VERSION_NAME") ?: "0.1.0"
        ndk { abiFilters += fipsAbis }
    }

    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFile)
                storePassword = signingProp("storePassword", "FIPS_RELEASE_STORE_PASSWORD")
                keyAlias = signingProp("keyAlias", "FIPS_RELEASE_KEY_ALIAS")
                keyPassword = signingProp("keyPassword", "FIPS_RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    buildFeatures { compose = true; aidl = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // The AIDL interface the node service implements, shared with clients.
    implementation(project(":client"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.10.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    // Whether any of the app is on screen, for the Bluetooth scan rate.
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    // The QR scanner: runs on the phone, with no Google Play services.
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    testImplementation("junit:junit:4.13.2")
    // The real org.json for JVM unit tests: android.jar's is stubs only.
    testImplementation("org.json:json:20250517")
}
