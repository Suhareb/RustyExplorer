import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val ndkVer = "27.2.12479018"
val rustAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")

android {
    namespace = "com.suhareb.rustyexplorer"
    compileSdk = 36
    ndkVersion = ndkVer

    defaultConfig {
        applicationId = "com.suhareb.rustyexplorer"
        minSdk = 26
        targetSdk = 35
        // CI sets these so each GitHub release has a higher version than the last (the in-app updater compares them).
        // Local builds keep your values.
        versionCode = System.getenv("RUSTY_VERSION_CODE")?.toIntOrNull() ?: 2
        versionName = System.getenv("RUSTY_VERSION_NAME") ?: "1.02"
        // GitHub Actions provides GITHUB_REPOSITORY ("owner/name"); the updater uses it unless you override it in Settings.
        buildConfigField("String", "UPDATE_REPO", "\"${System.getenv("GITHUB_REPOSITORY") ?: ""}\"")
        ndk { abiFilters += rustAbis }
    }

    // Release signing is opt-in: set these environment variables (e.g. from GitHub secrets).
    // No keystore or credentials are ever committed.
    val keystorePath = System.getenv("RUSTY_KEYSTORE_PATH")
    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("RUSTY_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("RUSTY_KEY_ALIAS")
                keyPassword = System.getenv("RUSTY_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keystorePath != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        aidl = true        // Shizuku file service interface
        buildConfig = true // version and update repository for the updater
    }

    sourceSets {
        getByName("main") {
            // Output of the cargo-ndk task below.
            jniLibs.srcDir(layout.buildDirectory.dir("rustJniLibs"))
        }
    }

    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

kotlin { jvmToolchain(17) }

// ---- Rust engine build -------------------------------------------------------------------
fun resolveNdkHome(): String {
    System.getenv("ANDROID_NDK_HOME")?.takeIf { it.isNotBlank() }?.let { return it }
    val localProps = rootProject.file("local.properties")
    val sdkFromProps = if (localProps.exists()) {
        Properties().apply { localProps.inputStream().use { load(it) } }.getProperty("sdk.dir")
    } else null
    val sdk = sdkFromProps ?: System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    ?: throw GradleException("Cannot locate the Android SDK. Set ANDROID_HOME or sdk.dir in local.properties.")
    return "$sdk/ndk/$ndkVer"
}

val rustEngineDir = rootProject.layout.projectDirectory.dir("rust-engine")
val rustOutDir = layout.buildDirectory.dir("rustJniLibs")

val cargoNdkBuild by tasks.registering(Exec::class) {
    group = "build"
    description = "Compiles rust-engine for Android ABIs with cargo-ndk into build/rustJniLibs."
    workingDir = rustEngineDir.asFile
    inputs.dir(rustEngineDir.dir("src"))
    inputs.file(rustEngineDir.file("Cargo.toml"))
    inputs.files(rustEngineDir.asFile.resolve("Cargo.lock"))
    outputs.dir(rustOutDir)
    doFirst { environment("ANDROID_NDK_HOME", resolveNdkHome()) }
    commandLine(
        listOf("cargo", "ndk") + rustAbis.flatMap { listOf("-t", it) } +
            listOf("-P", "26", "-o", rustOutDir.get().asFile.absolutePath, "build", "--release")
    )
}

tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(cargoNdkBuild) }

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
