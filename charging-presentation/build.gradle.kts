plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.chargingdisplay.display"
    compileSdk = 36
    defaultConfig { minSdk = 31 }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    api(project(":charging-data"))
    implementation(project(":core-shizuku"))
    implementation("androidx.annotation:annotation:1.9.1")
}
