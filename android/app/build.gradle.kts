plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.aswin.copycat"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.aswin.copycat"
        minSdk = 34 // built for the S24 Ultra; no back-compat branches
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }
    // Release = not debuggable, so `adb run-as` can't read the pairing key. Debug key is fine for sideloading.
    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("debug")
            // R8 drops the unused bulk of Compose: ~19 MB → a few MB. Nothing here uses reflection, so nothing to keep.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.06.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    testImplementation("junit:junit:4.13.2")
}
