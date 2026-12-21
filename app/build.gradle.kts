import java.util.Properties

plugins {
    id("platen.android.application")
    id("platen.android.compose")
    alias(libs.plugins.kotlin.serialization)
}

// Release signing: if keystore.properties sits next to this file, the release build is signed with it.
// The file and the keystore it names are gitignored and stay on this machine: they are the app's
// signing identity for updates (an update with a different key cannot install over an old one).
// Without the file the release build simply stays unsigned.
val signingProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

android {
    namespace = "io.github.zsozso01.platen"

    defaultConfig {
        applicationId = "io.github.zsozso01.platen"
        versionCode = 5
        versionName = "0.2.0"
    }

    signingConfigs {
        if (!signingProps.isEmpty()) {
            create("release") {
                storeFile = rootProject.file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        // A separate app on the phone: its own application id, so a debug build installs
        // side by side with a release build and can be told apart by name and package.
        // The label override lives in app/src/debug/res/values/strings.xml.
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (!signingProps.isEmpty()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    // Reproducible builds / F-Droid: no dependency-info blob that only Google can read.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    implementation(projects.core.model)
    implementation(projects.core.engine)
    implementation(projects.backend.raster)
    implementation(projects.backend.pdf)
    implementation(projects.route.ipp)
    implementation(projects.route.usb)
    implementation(projects.platform.usb)
    implementation(projects.transport.network)
    implementation(projects.platform.render)
    implementation(projects.platform.discovery)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.androidx.core.ktx)
    implementation(libs.compose.material.icons.core)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.coroutines.android)
}
