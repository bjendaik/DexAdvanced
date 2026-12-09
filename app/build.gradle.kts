plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.dexadvanced.app"
    compileSdk = 36
    packaging.jniLibs.useLegacyPackaging = true

    defaultConfig {
        applicationId = "com.dexadvanced.app"
        minSdk = 31
        targetSdk = 35
        versionCode = 100
        versionName = "0.4.92-dev"
        ndk.abiFilters += listOf("arm64-v8a", "x86_64")
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(project(":core-notifications"))
    implementation(project(":core-shizuku"))
    implementation(project(":feature-dexweb"))
    implementation(project(":feature-phonemirror"))
    implementation(project(":feature-multimonitor"))
    implementation(project(":feature-display"))
    implementation(project(":feature-bypass"))
    implementation(project(":feature-spen"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation(platform("androidx.compose:compose-bom:2025.02.00"))
    implementation("androidx.compose.material3:material3")
    testImplementation("junit:junit:4.13.2")
}
