import java.util.Properties
import java.io.FileInputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
}

val versionPropsFile = file("version.properties")
val versionProps = Properties()
if (versionPropsFile.exists()) {
    versionProps.load(FileInputStream(versionPropsFile))
}
var vCode = (versionProps["VERSION_CODE"] as? String)?.toInt() ?: 1
var vName = (versionProps["VERSION_NAME"] as? String) ?: "1.0.0"

// Increment the version *before* `android.defaultConfig` is configured so the
// APK and version.properties always agree. The previous implementation bumped
// inside taskGraph.whenReady(), which runs after configuration and therefore
// shipped an APK with the previous version while storing the next one.
val requestedTasks = gradle.startParameter.taskNames.map { it.substringAfterLast(':') }
val isAppBuild = requestedTasks.any {
    it.startsWith("assemble", ignoreCase = true) || it.startsWith("bundle", ignoreCase = true)
}
if (isAppBuild) {
    vCode += 1
    val parts = vName.split(".")
    if (parts.size == 3) {
        val patch = parts[2].toIntOrNull() ?: 0
        vName = "${parts[0]}.${parts[1]}.${patch + 1}"
    }
    versionProps["VERSION_CODE"] = vCode.toString()
    versionProps["VERSION_NAME"] = vName
    versionPropsFile.outputStream().use { versionProps.store(it, null) }
}

android {
    namespace = "com.linkecosystem.linkviewer"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.linkecosystem.linkviewer"
        minSdk = 24
        targetSdk = 34
        versionCode = vCode
        versionName = vName

        vectorDrawables { useSupportLibrary = true }

        // AdMob App ID is supplied from local.properties / gradle.properties when present.
        // The test App ID below is Google's official test value and is safe to ship.
        // NOTE: .get() is required — assigning the raw Provider stringifies it and
        // produces an INVALID app id in the manifest, which crashes the app at
        // startup ("The Google Mobile Ads SDK was initialized incorrectly...").
        val adMobAppId = providers.gradleProperty("ADMOB_APP_ID")
            .orElse("ca-app-pub-3940256099942544~3347511713")
            .get()
        manifestPlaceholders["ADMOB_APP_ID"] = adMobAppId
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.androidx.documentfile)

    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.livedata.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)

    implementation(libs.androidx.navigation.fragment.ktx)
    implementation(libs.androidx.navigation.ui.ktx)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.datastore.preferences)

    implementation(libs.kotlinx.coroutines.android)

    // Pdf-Viewer is vendored into app/src/main/java/com/rajat/pdfviewer (supersampled
    // 2x rendering for crisp zoom); no AAR dependency needed.
    implementation(libs.pdfbox.android)

    implementation(libs.play.services.ads)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
}
