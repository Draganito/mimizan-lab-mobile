import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// ---------------------------------------------------------------- Rust core
// The Mimizan Lab core is a Rust cdylib (../rust/mimizan-mobile, depending on
// the unchanged mimizan-core, pinned to one commit in its Cargo.toml). Gradle
// drives cargo-ndk and the UniFFI Kotlin generator so that a plain
// `./gradlew assembleDebug` builds everything.
//
// A rust/mimizan-mobile/.cargo/config.toml (see the Cargo.toml there) patches
// the core to the live sibling checkout; cargo then decides itself what is
// stale, so the task runs every time instead of trusting Gradle's inputs.

val rustDir = rootProject.file("../rust/mimizan-mobile")
val liveCore = rustDir.resolve(".cargo/config.toml").exists()
val rustProfile = (project.findProperty("mimizan.rustProfile") as String?) ?: "release"
val separationBench = providers.gradleProperty("mimizan.separationBench").orNull == "true"
val rustAbi = "arm64-v8a"
val rustJniLibs = layout.buildDirectory.dir("rust/jniLibs")
val uniffiOut = layout.buildDirectory.dir("generated/uniffi/kotlin")
val androidPlatform = libs.versions.minSdk.get()

fun ndkHome(): String {
    System.getenv("ANDROID_NDK_HOME")?.let { return it }
    val sdk = System.getenv("ANDROID_HOME")
        ?: System.getenv("ANDROID_SDK_ROOT")
        ?: run {
            val lp = rootProject.file("local.properties")
            if (lp.exists()) {
                Properties().also { p -> lp.inputStream().use { p.load(it) } }.getProperty("sdk.dir")
            } else null
        }
        ?: "${System.getProperty("user.home")}/.local/opt/android-sdk"
    val ndks = file("$sdk/ndk").listFiles()?.filter { it.isDirectory }?.sortedBy { it.name } ?: emptyList()
    return ndks.lastOrNull()?.absolutePath ?: error("No NDK found under $sdk/ndk; install one with sdkmanager")
}

val cargoBuild = tasks.register<Exec>("cargoBuild") {
    group = "rust"
    description = "cargo-ndk build of libmimizan_mobile.so ($rustAbi, $rustProfile)"
    workingDir = rustDir
    val ndk = ndkHome()
    inputs.dir(rustDir.resolve("src"))
    inputs.file(rustDir.resolve("Cargo.toml"))
    inputs.file(rustDir.resolve("Cargo.lock"))
    inputs.file(rustDir.resolve("build.rs"))
    inputs.file(rustDir.resolve("uniffi.toml"))
    if (liveCore) outputs.upToDateWhen { false }
    inputs.property("profile", rustProfile)
    inputs.property("separationBench", separationBench)
    inputs.property("platform", androidPlatform)
    // Another NDK links and strips another library.
    inputs.property("ndk", ndk)
    outputs.dir(rustJniLibs)
    environment("ANDROID_NDK_HOME", ndk)
    val args = mutableListOf(
        "cargo", "ndk", "-t", rustAbi, "--platform", androidPlatform,
        "-o", rustJniLibs.get().asFile.absolutePath, "build", "--lib",
    )
    if (rustProfile == "release") args += "--release"
    if (separationBench) args += listOf("--features", "separation-bench")
    commandLine(args)
}

val generateUniffiBindings = tasks.register<Exec>("generateUniffiBindings") {
    group = "rust"
    description = "UniFFI Kotlin bindings from the compiled library (library mode)"
    dependsOn(cargoBuild)
    workingDir = rustDir
    val lib = rustJniLibs.map { it.file("$rustAbi/libmimizan_mobile.so") }
    inputs.file(lib)
    inputs.file(rustDir.resolve("uniffi.toml"))
    outputs.dir(uniffiOut)
    commandLine(
        "cargo", "run", "--quiet", "--features", "bindgen", "--bin", "uniffi-bindgen", "--",
        "generate", "--library", lib.get().asFile.absolutePath,
        "--language", "kotlin", "--no-format",
        "--out-dir", uniffiOut.get().asFile.absolutePath,
    )
}

// ------------------------------------------------------------------ Android

android {
    namespace = "ch.bojovic.mimizanlab"
    compileSdk = libs.versions.compileSdk.get().toInt()
    compileSdkMinor = libs.versions.compileSdkMinor.get().toInt()
    // Same NDK cargo-ndk links against, so AGP can strip the Rust library.
    ndkVersion = file(ndkHome()).name

    defaultConfig {
        applicationId = "ch.bojovic.mimizanlab"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 110
        versionName = "0.17.51"
        if (separationBench) {
            applicationIdSuffix = ".separationbench"
            versionNameSuffix = "-bench"
        }
        ndk { abiFilters += rustAbi }
    }

    // A release key, when android/keystore.properties exists (git-ignored):
    //   storeFile=/absolute/path/to/mimizan-lab.jks
    //   storePassword=...
    //   keyAlias=...
    //   keyPassword=...
    // Without it the release APK is signed with the debug key, as every
    // release so far. Android treats the two as different apps; the first
    // APK with the release key needs an uninstall on the phone.
    val releaseKey = rootProject.file("keystore.properties").takeIf { it.exists() }?.let { f ->
        Properties().also { p -> f.inputStream().use { p.load(it) } }
    }
    signingConfigs {
        if (releaseKey != null) {
            create("release") {
                storeFile = file(releaseKey.getProperty("storeFile"))
                storePassword = releaseKey.getProperty("storePassword")
                keyAlias = releaseKey.getProperty("keyAlias")
                keyPassword = releaseKey.getProperty("keyPassword")
            }
        }
    }

    // Two stores, one app. `github` is the APK on the releases page:
    // everything owned, no Play Billing in it. `play` is the Play Store
    // build with the one-time purchase for full-resolution export.
    flavorDimensions += "store"
    productFlavors {
        create("github") { dimension = "store" }
        create("play") { dimension = "store" }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (releaseKey != null) "release" else "debug")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
    }

    sourceSets {
        if (separationBench) {
            for (type in listOf("debug", "release")) {
                getByName(type).res.directories.add("src/benchmark/res")
            }
        }
        getByName("main") {
            kotlin.directories.add(uniffiOut.get().asFile.absolutePath)
            jniLibs.directories.add(rustJniLibs.get().asFile.absolutePath)
        }
    }

    packaging {
        jniLibs {
            // JNA ships its own natives per ABI; keep them uncompressed for JNA's loader.
            useLegacyPackaging = false
        }
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
    }
}

val syncCameras = tasks.register<Copy>("syncCameras") {
    group = "rust"
    description = "cameras/ into assets, so the JSON is not edited in two places"
    from(rootProject.file("../cameras"))
    into("src/main/assets/cameras")
}

tasks.named("preBuild") {
    dependsOn(generateUniffiBindings)
    dependsOn(syncCameras)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.kotlinx.coroutines.android)
    implementation("${libs.jna.get()}@aar")
    "playImplementation"(libs.billing.ktx)
    debugImplementation(libs.compose.ui.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
