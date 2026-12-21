plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.paparazzi)
}

/** A release signing value: Gradle property `carReader.<name>` or environment variable `CAR_READER_<NAME>`. */
fun releaseSigning(name: String): String? =
    providers.gradleProperty("carReader.$name").orNull
        ?: providers.environmentVariable("CAR_READER_" + name.replace(Regex("([A-Z])"), "_$1").uppercase()).orNull

android {
    namespace = "io.carreader.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.carreader.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 12
        versionName = "0.2.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        // Committed debug key, for development only: every machine signs debug builds the same way. Anyone can
        // sign with it, so an APK given to other people is never a debug build.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        // The key of the APKs that are handed out. It lives outside the repository: its location and passwords
        // come from ~/.gradle/gradle.properties (carReader.keystore...) or the environment (CAR_READER_KEYSTORE...).
        // Without it a release build stays unsigned and cannot be installed.
        releaseSigning("keystore")?.let { store ->
            create("release") {
                storeFile = file(store)
                storePassword = releaseSigning("keystorePassword")
                keyAlias = releaseSigning("keyAlias")
                keyPassword = releaseSigning("keyPassword")
            }
        }
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
        // Robolectric tests start the real activity, with the app's resources.
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":brands:vag"))
    implementation(project(":brands:stellantis"))
    implementation(project(":brands:toyota"))
    implementation(project(":brands:ford"))
    implementation(project(":brands:mercedes"))
    implementation(project(":brands:smart"))
    implementation(project(":sim"))
    implementation(libs.coroutines.android)
    implementation(libs.core.ktx)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons)
    implementation(libs.compose.tooling.preview)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
}
