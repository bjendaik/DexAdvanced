plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val enableChargingSamples = providers.gradleProperty("enableChargingSamples").orNull == "true"

android {
    namespace = "com.chargingdisplay.test"
    compileSdk = 36
    defaultConfig {
        minSdk = 31
        buildConfigField("String", "SOURCE_VERSION", "\"0.6\"")
        buildConfigField("boolean", "CHARGING_TEST_DATA", "false")
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        debug {
            buildConfigField("boolean", "CHARGING_TEST_DATA", enableChargingSamples.toString())
        }
    }

    buildFeatures {
        aidl = true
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
    implementation(project(":charging-data"))
    implementation(project(":charging-presentation"))
    implementation(project(":core-shizuku"))
    implementation(platform("androidx.compose:compose-bom:2025.02.00"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
}
